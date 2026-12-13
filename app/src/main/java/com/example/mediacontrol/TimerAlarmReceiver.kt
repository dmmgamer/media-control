package com.example.mediacontrol

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * 定时到点由 AlarmManager 唤醒。即使息屏进入 Doze 或服务进程已被系统回收，
 * 也能重新读取网易云会话并暂停播放。
 */
class TimerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != MediaControlService.ACTION_TIMER_EXPIRE) return

        val hub = MediaHub(context)
        hub.start()
        hub.pause()
        hub.stop()

        AppState.updateTimerEndAt(0L)
        context.getSharedPreferences(MediaControlService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(MediaControlService.KEY_TIMER_END_AT, 0L)
            .putInt(MediaControlService.KEY_TIMER_PRESET, 0)
            .apply()

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MediaControlService::class.java)
                    .setAction(MediaControlService.ACTION_TIMER_EXPIRE)
            )
        } catch (_: Exception) {
            // 后台启动前台服务被拒时，暂停动作已完成，仅通知不再刷新
        }
    }
}
