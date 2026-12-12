package com.example.mediacontrol

import android.service.notification.NotificationListenerService

/**
 * 仅用于取得「通知使用权」：MediaSessionManager.getActiveSessions 要求调用方是已启用的
 * NotificationListenerService，否则会抛 SecurityException。
 */
class MediaNotificationListener : NotificationListenerService()
