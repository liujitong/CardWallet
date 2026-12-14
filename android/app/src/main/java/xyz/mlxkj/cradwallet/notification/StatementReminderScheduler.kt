package xyz.mlxkj.cradwallet.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class StatementReminderScheduler @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs = context.getSharedPreferences("statement_reminders", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        _enabled.value = value
        if (value) scheduleNext() else cancel()
    }

    fun scheduleNext() {
        if (!_enabled.value) return
        val alarm = context.getSystemService(AlarmManager::class.java)
        val trigger = nextTriggerMillis()
        // 精确闹钟权限被收回（Android 12+ 用户可随时在系统设置里关掉）时降级为不精确闹钟：
        // 提醒可能晚几分钟，但绝不会因为抛 SecurityException 让整个进程崩掉。
        if (alarm.canScheduleExactAlarms()) alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent())
        else alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pendingIntent())
    }

    /**
     * 下一次提醒的时间点：今天中午 12:00；已经过点则是明天中午 12:00。
     *
     * 设置页用它显示「下次提醒：…」，让用户能确认闹钟真的排上了。
     */
    fun nextTriggerMillis(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 12)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    fun cancel() = context.getSystemService(AlarmManager::class.java).cancel(pendingIntent())
    fun canScheduleExactly(): Boolean = context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    private fun pendingIntent() = PendingIntent.getBroadcast(context, 2600, Intent(context, StatementReminderReceiver::class.java).setAction(ACTION_DAILY), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    companion object {
        const val KEY_ENABLED = "enabled"
        const val ACTION_DAILY = "xyz.mlxkj.cradwallet.STATEMENT_DAILY"
    }
}
