package com.example.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.data.local.AppDatabase
import com.example.data.model.EventBooking
import com.example.ui.strings.AppLanguage
import com.example.ui.strings.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AlarmReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "studio_event_alarm_channel_v3"
        const val CHANNEL_NAME = "Studio Event Alarms"
        const val EXTRA_EVENT_ID = "extra_event_id"
        const val EXTRA_EVENT_NAME = "extra_event_name"
        const val EXTRA_EVENT_DATE = "extra_event_date"
        const val EXTRA_EVENT_TIME = "extra_event_time"
        const val EXTRA_EVENT_LOCATION = "extra_event_location"
        const val EXTRA_CUSTOMER_NAME = "extra_customer_name"
        const val EXTRA_CUSTOMER_MOBILE = "extra_customer_mobile"

        const val ACTION_TRIGGER_ALARM = "com.example.receiver.ACTION_TRIGGER_ALARM"
        const val ACTION_STOP_ALARM = "com.example.receiver.ACTION_STOP_ALARM"

        private const val TAG = "AlarmReceiver"
        private const val AUTO_STOP_DELAY_MS = 60_000L

        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeRingtone: Ringtone? = null

        @Volatile
        private var activeAutoStopRunnable: Runnable? = null

        fun stopAlarm(context: Context, eventId: Long? = null) {
            // 1. Cancel any pending auto-stop timer
            activeAutoStopRunnable?.let { mainHandler.removeCallbacks(it) }
            activeAutoStopRunnable = null

            // 2. Stop active ringtone immediately
            try {
                activeRingtone?.stop()
                activeRingtone = null
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping ringtone", e)
            }

            // 3. Cancel notification & AlarmManager PendingIntent and ensure reminder is disabled in DB
            if (eventId != null && eventId > 0) {
                val appContext = context.applicationContext
                try {
                    val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(eventId.toInt())
                } catch (e: Exception) {
                    Log.e(TAG, "Error cancelling notification", e)
                }

                try {
                    AlarmScheduler.cancelAlarmForReminder(appContext, eventId)
                } catch (e: Exception) {
                    Log.e(TAG, "Error cancelling scheduled alarm", e)
                }

                receiverScope.launch {
                    try {
                        AppDatabase.getInstance(appContext).eventDao().disableReminder(eventId)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error disabling reminder in DB", e)
                    }
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val action = intent.action

        // 1. Device Reboot: reschedule only valid future alarms and NEVER ring on boot
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            val pendingResult = goAsync()
            receiverScope.launch {
                try {
                    AlarmScheduler.rescheduleAllActiveAlarms(appContext)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        val eventId = intent.getLongExtra(EXTRA_EVENT_ID, -1L)

        // 2. Action to STOP / Dismiss the alarm
        if (action == ACTION_STOP_ALARM) {
            val pendingResult = goAsync()
            stopAlarm(appContext, if (eventId > 0) eventId else null)
            receiverScope.launch {
                try {
                    if (eventId > 0) {
                        AppDatabase.getInstance(appContext).eventDao().disableReminder(eventId)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error persisting alarm stop state", e)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        // 3. Ignore invalid / non-event broadcasts
        if (eventId <= 0L) {
            Log.d(TAG, "Ignoring broadcast with invalid eventId: $eventId, action: $action")
            return
        }

        // 4. Validate event & customer on background IO thread via goAsync() so Room never throws on main thread
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                val db = AppDatabase.getInstance(appContext)
                val event = db.eventDao().getEventById(eventId)
                if (event == null || !event.reminderEnabled || event.status == EventBooking.STATUS_COMPLETED) {
                    Log.d(TAG, "Event $eventId was deleted, completed, or reminder already OFF. Skipping alarm.")
                    AlarmScheduler.cancelAlarmForReminder(appContext, eventId)
                    return@launch
                }

                val customer = db.customerDao().getCustomerById(event.customerId)
                if (customer == null) {
                    Log.d(TAG, "Customer ${event.customerId} was deleted from app. Skipping alarm.")
                    AlarmScheduler.cancelAlarmForReminder(appContext, eventId)
                    return@launch
                }

                // Mark reminder OFF immediately and cancel PendingIntent so this alarm NEVER rings a second time
                db.eventDao().disableReminder(eventId)
                AlarmScheduler.cancelAlarmForReminder(appContext, eventId)

                // Always use up-to-date customer & event details from DB (fallback to intent extras)
                val eventName = event.eventName.ifBlank {
                    intent.getStringExtra(EXTRA_EVENT_NAME) ?: "ઇવેન્ટ શૂટ"
                }
                val customerName = customer.name.ifBlank {
                    event.customerName.ifBlank { intent.getStringExtra(EXTRA_CUSTOMER_NAME) ?: "" }
                }
                val customerMobile = customer.displayMobile.ifBlank {
                    event.displayCustomerMobile.ifBlank { intent.getStringExtra(EXTRA_CUSTOMER_MOBILE) ?: "" }
                }
                val eventDate = event.eventDate.ifBlank {
                    intent.getStringExtra(EXTRA_EVENT_DATE) ?: ""
                }
                val eventTime = event.eventTime.ifBlank {
                    intent.getStringExtra(EXTRA_EVENT_TIME) ?: ""
                }
                val eventLocation = event.eventLocation.ifBlank {
                    intent.getStringExtra(EXTRA_EVENT_LOCATION) ?: ""
                }

                showAlarmNotificationAndRing(
                    context = appContext,
                    eventId = eventId,
                    eventName = eventName,
                    customerName = customerName,
                    customerMobile = customerMobile,
                    eventDate = eventDate,
                    eventTime = eventTime,
                    eventLocation = eventLocation
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error handling event alarm for eventId=$eventId", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun showAlarmNotificationAndRing(
        context: Context,
        eventId: Long,
        eventName: String,
        customerName: String,
        customerMobile: String,
        eventDate: String,
        eventTime: String,
        eventLocation: String
    ) {
        val langCode = context.getSharedPreferences("maruti_studio_prefs", Context.MODE_PRIVATE)
            .getString("app_language", AppLanguage.GUJARATI.name) ?: AppLanguage.GUJARATI.name
        val currentLang = try {
            AppLanguage.valueOf(langCode)
        } catch (_: Exception) {
            AppLanguage.GUJARATI
        }
        val strings = AppStrings.get(currentLang)

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val defaultAlarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: Settings.System.DEFAULT_ALARM_ALERT_URI

        // Setup Notification Channel (silent channel + vibration; audio is played cleanly via activeRingtone so Stop silences it immediately with zero double-sound)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Photography Studio upcoming event alarm alerts"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
                setSound(null, null)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                enableLights(true)
            }
            notificationManager.createNotificationChannel(channel)
        }

        // Action Intent: "🛑 Stop Alarm" button right on notification card
        val stopIntent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_STOP_ALARM
            putExtra(EXTRA_EVENT_ID, eventId)
        }
        val pendingStopIntent = PendingIntent.getBroadcast(
            context,
            (eventId + 100000).toInt(),
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            strings.alarmStopAction,
            pendingStopIntent
        ).build()

        // Delete Intent: If user swipes away the notification, stop the ringtone immediately
        val deleteIntent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_STOP_ALARM
            putExtra(EXTRA_EVENT_ID, eventId)
        }
        val pendingDeleteIntent = PendingIntent.getBroadcast(
            context,
            (eventId + 200000).toInt(),
            deleteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Content Intent: Tapping notification opens MainActivity and silences alarm
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_event_id", eventId)
            putExtra("stop_alarm", true)
        }
        val pendingContentIntent = PendingIntent.getActivity(
            context,
            eventId.toInt(),
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Prominent Title with Customer Name + Event Name
        val notificationTitle = if (customerName.isNotBlank()) {
            "${strings.alarmNotificationTitle}: $customerName - $eventName"
        } else {
            "${strings.alarmNotificationTitle}: $eventName"
        }

        // Detailed Body with Customer Name, Event Name, Date, Time, Mobile, and Location
        val dateTimeDisplay = listOf(eventDate, eventTime).filter { it.isNotBlank() }.joinToString(" • ")
        val detailText = buildString {
            if (customerName.isNotBlank()) append("${strings.alarmCustomerPrefix}: $customerName\n")
            if (eventName.isNotBlank()) append("${strings.eventNameLabel}: $eventName\n")
            if (dateTimeDisplay.isNotBlank()) append("${strings.alarmTimePrefix}: $dateTimeDisplay\n")
            if (customerMobile.isNotBlank()) append("${strings.alarmMobilePrefix}: $customerMobile\n")
            if (eventLocation.isNotBlank()) append("${strings.alarmLocationPrefix}: $eventLocation")
        }.trim().ifBlank { "તમારી ફોટોગ્રાફી ઇવેન્ટ નજીક છે! સમયસર પહોંચવાની તૈયારી કરો." }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(notificationTitle)
            .setContentText(detailText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detailText))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pendingContentIntent)
            .setDeleteIntent(pendingDeleteIntent)
            .setFullScreenIntent(pendingContentIntent, true)
            .addAction(stopAction)
            .setVibrate(longArrayOf(0, 600, 300, 600, 300, 600))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        try {
            notificationManager.notify(eventId.toInt(), notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to display alarm notification", e)
        }

        // Play alarm sound cleanly on main looper and store active reference for instant stopping
        mainHandler.post {
            try {
                activeAutoStopRunnable?.let { mainHandler.removeCallbacks(it) }
                activeRingtone?.stop()
                val ringtone = RingtoneManager.getRingtone(context, defaultAlarmUri)
                if (ringtone != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        ringtone.audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ringtone.isLooping = true
                    }
                    ringtone.play()
                    activeRingtone = ringtone

                    // Auto-silence ringtone after 60 seconds if untouched
                    val autoStop = Runnable {
                        try {
                            activeRingtone?.stop()
                            activeRingtone = null
                        } catch (_: Exception) {
                        }
                    }
                    activeAutoStopRunnable = autoStop
                    mainHandler.postDelayed(autoStop, AUTO_STOP_DELAY_MS)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to play alarm ringtone", e)
            }
        }
    }
}
