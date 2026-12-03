package com.github.avbox.osc.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess

/** 立即重启。 */
fun restartApp(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(launch) }.isFailure) return
    Process.killProcess(Process.myPid())
    exitProcess(0)
}

/**
 * 延迟重启：先把提示展示完，再结束当前进程，由闹钟把应用重新拉起。
 *
 * 不能「先拉起再自杀」——自杀发生在应用已回到前台之后，会把前台进程干掉并退回桌面。
 * 这里改成先排一个几百毫秒后的闹钟，再结束自身进程，由系统重新启动。
 */
fun restartAppWithDelay(context: Context, delayMillis: Long = 700L) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (launch == null) {
        restartApp(context)
        return
    }
    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    val pending = PendingIntent.getActivity(
        context,
        RESTART_REQUEST_CODE,
        launch,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    val scheduled = alarm != null && runCatching {
        alarm.set(AlarmManager.RTC, System.currentTimeMillis() + delayMillis, pending)
    }.isSuccess
    if (!scheduled) {
        // 闹钟不可用时退化为直接拉起，至少不留白屏
        runCatching { context.startActivity(launch) }
    }
    Handler(Looper.getMainLooper()).postDelayed({
        Process.killProcess(Process.myPid())
        exitProcess(0)
    }, delayMillis / 2)
}

private const val RESTART_REQUEST_CODE = 0x4A50
