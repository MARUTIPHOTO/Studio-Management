package com.example.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.MainActivity
import com.example.data.local.AppDatabase
import com.example.data.model.EventBooking
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

object AlarmScheduler {

    private const val TAG = "AlarmScheduler"

    /**
     * Accurately combines eventDate (e.g. "25 Nov 2026") and eventTime (e.g. "10:00 AM")
     * into exact epoch milliseconds (with seconds/millis zeroed out) so reminders ring
     * strictly according to the chosen event date & time rather than the time the form was opened.
     */
    fun parseEventDateTimeMillis(
        eventDate: String,
        eventTime: String,
        fallbackDateMillis: Long = 0L
    ): Long {
        val cleanDate = eventDate.trim()
        val cleanTime = eventTime.trim()

        if (cleanDate.isNotBlank() && cleanTime.isNotBlank()) {
            val combined = "$cleanDate $cleanTime"
            val combinedFormats = listOf(
                "dd MMM yyyy hh:mm a",
                "dd MMM yyyy h:mm a",
                "dd MMMM yyyy hh:mm a",
                "dd MMMM yyyy h:mm a",
                "dd MMM yyyy HH:mm",
                "dd/MM/yyyy hh:mm a",
                "dd/MM/yyyy HH:mm"
            )
            for (pattern in combinedFormats) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.ENGLISH).apply {
                        isLenient = false
                    }
                    val parsed = sdf.parse(combined)
                    if (parsed != null) {
                        val cal = Calendar.getInstance().apply {
                            time = parsed
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        return cal.timeInMillis
                    }
                } catch (_: Exception) {
                }
            }
        }

        // Fallback: parse date or use fallbackDateMillis, then overlay parsed time if available
        var baseMillis = fallbackDateMillis
        if (cleanDate.isNotBlank()) {
            val dateFormats = listOf("dd MMM yyyy", "dd MMMM yyyy", "dd/MM/yyyy")
            for (pattern in dateFormats) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.ENGLISH).apply {
                        isLenient = false
                    }
                    val parsed = sdf.parse(cleanDate)
                    if (parsed != null) {
                        baseMillis = parsed.time
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (baseMillis <= 0L) {
            baseMillis = System.currentTimeMillis()
        }

        val cal = Calendar.getInstance().apply {
            timeInMillis = baseMillis
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        if (cleanTime.isNotBlank()) {
            val timeFormats = listOf("hh:mm a", "h:mm a", "HH:mm")
            for (pattern in timeFormats) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.ENGLISH).apply {
                        isLenient = false
                    }
                    val parsedTime = sdf.parse(cleanTime)
                    if (parsedTime != null) {
                        val timeCal = Calendar.getInstance().apply { time = parsedTime }
                        cal.set(Calendar.HOUR_OF_DAY, timeCal.get(Calendar.HOUR_OF_DAY))
                        cal.set(Calendar.MINUTE, timeCal.get(Calendar.MINUTE))
                        cal.set(Calendar.SECOND, 0)
                        cal.set(Calendar.MILLISECOND, 0)
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }

        return cal.timeInMillis
    }

    fun setAlarmForReminder(
        context: Context,
        timeInMillis: Long,
        eventId: Long = System.currentTimeMillis(),
        eventName: String = "Photography Event",
        customerName: String = "",
        customerMobile: String = "",
        eventDate: String = "",
        eventTime: String = "",
        eventLocation: String = ""
    ) {
        // Always cancel any previous alarm for this event first to prevent duplicates
        cancelAlarmForReminder(context, eventId)

        // If reminder time has already passed according to device clock, don't schedule
        if (timeInMillis <= System.currentTimeMillis()) {
            Log.d(TAG, "Skipping past alarm for event $eventId: $timeInMillis <= ${System.currentTimeMillis()}")
            return
        }

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_TRIGGER_ALARM
            putExtra(AlarmReceiver.EXTRA_EVENT_ID, eventId)
            putExtra(AlarmReceiver.EXTRA_EVENT_NAME, eventName)
            putExtra(AlarmReceiver.EXTRA_CUSTOMER_NAME, customerName)
            putExtra(AlarmReceiver.EXTRA_CUSTOMER_MOBILE, customerMobile)
            putExtra(AlarmReceiver.EXTRA_EVENT_DATE, eventDate)
            putExtra(AlarmReceiver.EXTRA_EVENT_TIME, eventTime)
            putExtra(AlarmReceiver.EXTRA_EVENT_LOCATION, eventLocation)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            eventId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_event_id", eventId)
            putExtra("stop_alarm", true)
        }
        val showPendingIntent = PendingIntent.getActivity(
            context,
            eventId.toInt(),
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            // Using setAlarmClock ensures it rings at the exact device clock time,
            // bypasses battery saver/Doze, and behaves as a genuine one-time alarm clock.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                alarmManager.setAlarmClock(
                    AlarmManager.AlarmClockInfo(timeInMillis, showPendingIntent),
                    pendingIntent
                )
                Log.d(TAG, "AlarmClock set successfully for event $eventId at time: $timeInMillis")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeInMillis, pendingIntent)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, timeInMillis, pendingIntent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "setAlarmClock failed, falling back to setExactAndAllowWhileIdle", e)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeInMillis, pendingIntent)
                } else {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, timeInMillis, pendingIntent)
                }
            } catch (ex: Exception) {
                try {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeInMillis, pendingIntent)
                } catch (fallbackEx: Exception) {
                    Log.e(TAG, "Failed to schedule alarm", fallbackEx)
                }
            }
        }
    }

    fun cancelAlarmForReminder(context: Context, eventId: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        // Cancel current action-tagged PendingIntent
        val actionIntent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_TRIGGER_ALARM
        }
        val actionPendingIntent = PendingIntent.getBroadcast(
            context,
            eventId.toInt(),
            actionIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (actionPendingIntent != null) {
            alarmManager.cancel(actionPendingIntent)
            actionPendingIntent.cancel()
            Log.d(TAG, "Alarm cancelled for event $eventId")
        }

        // Also cancel any legacy PendingIntent (scheduled without action in previous builds)
        val legacyIntent = Intent(context, AlarmReceiver::class.java)
        val legacyPendingIntent = PendingIntent.getBroadcast(
            context,
            eventId.toInt(),
            legacyIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (legacyPendingIntent != null) {
            alarmManager.cancel(legacyPendingIntent)
            legacyPendingIntent.cancel()
            Log.d(TAG, "Legacy alarm cancelled for event $eventId")
        }
    }

    /**
     * Re-schedules all future active event alarms after device reboot (BOOT_COMPLETED).
     * Already-passed or disabled reminders are skipped so they never ring unexpectedly.
     */
    suspend fun rescheduleAllActiveAlarms(context: Context) {
        try {
            val db = AppDatabase.getInstance(context)
            val activeEvents = db.eventDao().getActiveReminderEvents()
            val now = System.currentTimeMillis()

            for (event in activeEvents) {
                if (!event.reminderEnabled || event.status == EventBooking.STATUS_COMPLETED) continue
                val customer = db.customerDao().getCustomerById(event.customerId) ?: continue

                val eventTimeMillis = parseEventDateTimeMillis(
                    eventDate = event.eventDate,
                    eventTime = event.eventTime,
                    fallbackDateMillis = event.eventDateMillis
                )
                val reminderTimeMillis = calculateReminderTimeMillis(
                    eventTimeInMillis = eventTimeMillis,
                    selectedOption = event.reminderPreset,
                    customSelectedTimeInMillis = event.reminderTimeMillis ?: 0L
                )

                if (reminderTimeMillis > now) {
                    setAlarmForReminder(
                        context = context,
                        timeInMillis = reminderTimeMillis,
                        eventId = event.id,
                        eventName = event.eventName,
                        customerName = customer.name.ifBlank { event.customerName },
                        customerMobile = customer.displayMobile.ifBlank { event.displayCustomerMobile },
                        eventDate = event.eventDate,
                        eventTime = event.eventTime,
                        eventLocation = event.eventLocation
                    )
                } else {
                    // Past reminder - mark disabled so it never triggers later
                    db.eventDao().disableReminder(event.id)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reschedule alarms after boot", e)
        }
    }

    /**
     * Computes the reminder time in millis from event date/time and selected preset option:
     * - "1_day" / "૧ દિવસ પહેલા"
     * - "12_hours" / "૧૨ કલાક પહેલા"
     * - "6_hours" / "૬ કલાક પહેલા"
     * - "3_hours" / "૩ કલાક પહેલા"
     * - "1_hour" / "૧ કલાક પહેલા"
     * - "exact_time" / "ઇવેન્ટ સમયે જ (Exact Time)"
     * - "custom" / "કસ્ટમ સમય"
     */
    fun calculateReminderTimeMillis(
        eventTimeInMillis: Long,
        selectedOption: String,
        customSelectedTimeInMillis: Long = 0L
    ): Long {
        return when (selectedOption.trim()) {
            "1_day", "૧ દિવસ પહેલા", "1 दिन पहले", "1 Day Before" -> {
                eventTimeInMillis - (24 * 60 * 60 * 1000L)
            }
            "12_hours", "૧૨ કલાક પહેલા", "12 घंटे पहले", "12 Hours Before" -> {
                eventTimeInMillis - (12 * 60 * 60 * 1000L)
            }
            "6_hours", "૬ કલાક પહેલા", "6 घंटे पहले", "6 Hours Before" -> {
                eventTimeInMillis - (6 * 60 * 60 * 1000L)
            }
            "3_hours", "૩ કલાક પહેલા", "3 घंटे पहले", "3 Hours Before" -> {
                eventTimeInMillis - (3 * 60 * 60 * 1000L)
            }
            "1_hour", "૧ કલાક પહેલા", "1 घंटा पहले", "1 Hour Before" -> {
                eventTimeInMillis - (1 * 60 * 60 * 1000L)
            }
            "exact_time", "ઇવેન્ટ સમયે જ", "ઇવેન્ટ સમયે", "इवेंट के समय", "At Event Time" -> {
                eventTimeInMillis
            }
            "custom", "કસ્ટમ સમય", "कस्टम समय", "Custom" -> {
                if (customSelectedTimeInMillis > 0L) customSelectedTimeInMillis else eventTimeInMillis
            }
            else -> eventTimeInMillis
        }
    }
}
