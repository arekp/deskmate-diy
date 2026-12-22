package pl.arekp.deskmate.schedule

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import org.json.JSONObject
import pl.arekp.deskmate.personal.WriteOperation
import java.io.File
import java.io.FileNotFoundException
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException

class AgendaReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        thread {
            try {
                Scheduler(context.applicationContext).update()
            } catch (e: Exception) {
                pl.arekp.deskmate.DiagLog.e("Alarmy", "Nie udało się odświeżyć alarmów: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}

internal class Scheduler(private val context: Context) {
    private val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val file = AtomicFile(File(context.noBackupFilesDir, "agenda-owner-v1.json"))
    val meetings = Meetings(context)
    val exact get() = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()
    val enabled get() = (Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun load(): Schedule {
        val bytes = try { file.readFully() } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return Schedule()
        }
        return Schedule.read(JSONObject(bytes.decodeToString()))
    }

    private fun save(state: Schedule) {
        val bytes = state.json().toString().encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        check(file.readFully().contentEquals(bytes))
    }

    fun form(op: WriteOperation, launch: () -> Unit): String = synchronized(lock) {
        val state = load()
        if (state.previous(op) != null) return@synchronized state.result(op)
        val row = state.prepare(op, null).put("form", true)
        save(state)
        try {
            launch()
            row.put("result", "Zatwierdź zapis w kalendarzu.")
            save(state)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reject(UNKNOWN)
        }
        state.result(op)
    }

    fun update(op: WriteOperation? = null, guard: () -> Unit = {},
               change: Schedule.(Clocks) -> Unit = {}): Schedule = synchronized(lock) {
        guard()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Alarmy", NotificationManager.IMPORTANCE_HIGH))
        val state = load()
        val previous = op?.let { state.previous(it) }
        if (previous?.has("result") == true) return@synchronized state
        val replay = previous != null
        val existing = state.alarms.mapTo(mutableSetOf()) { it.id }
        val now = Clocks(System.currentTimeMillis(), SystemClock.elapsedRealtime(),
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT))
        if (!replay) state.change(now)
        val paused = mutableListOf<Alarm>()
        val active = state.alarms.mapNotNull { a ->
            when {
                a.fired || a.meeting.isEmpty() -> a
                a.meeting.substringBefore(':').toLong() !in state.selected -> null
                else -> try {
                    a.moved(meetings.resolve(a.meeting, state.selected))
                } catch (_: Exception) {
                    paused.add(a)
                    null
                }
            }
        }
        if (state.alarms.any { alarm -> alarm.id !in existing && active.none { it.id == alarm.id } })
            reject("Nie można potwierdzić terminu spotkania. Odśwież plan dnia.")
        val prepared = Schedule((active + paused).toMutableList(), state.selected, state.operations)
        if (op != null && !replay) {
            val added = active.singleOrNull { it.id !in existing }
            if (added != null && added.due <= now.utc) reject("Wybierz przyszły termin.")
            prepared.prepare(op, added)
        }
        guard()
        // Zapisz zamiar przed kontaktem z AlarmManager, jeszcze bez flagi fired.
        if (!replay && (op != null || existing != prepared.alarms.map { it.id }.toSet())) save(prepared)
        val (updated, count) = active.settle(now, enabled)
        val result = Schedule((updated + paused).toMutableList(), state.selected, state.operations)
        val upcoming = updated.filter { !it.fired && it.due > now.utc }
        val precise = exact
        plan(AlarmManager.ELAPSED_REALTIME_WAKEUP, upcoming.filter { it.elapsed >= 0 }.minOfOrNull { it.elapsed }, precise)
        plan(AlarmManager.RTC_WAKEUP, upcoming.filter { it.elapsed < 0 }.minOfOrNull { it.due }, precise)
        // Calendar broadcasts vary by provider. Keep a backup refresh even after exact access is revoked.
        val refresh = operation(10)
        if (result.alarms.any { !it.fired }) {
            manager.setInexactRepeating(AlarmManager.ELAPSED_REALTIME, now.elapsed + 900000,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES, refresh)
        } else manager.cancel(refresh)
        result.registered(upcoming, precise)
        save(result)
        if (count > 0) {
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Alfred • Alarm")
                .setContentText("Liczba powiadomień: $count")
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                notification.setContentIntent(PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE))
            }
            notifications.notify(4193, notification.build())
        } else if (updated.none { it.fired }) notifications.cancel(4193)
        result
    }

    private fun operation(code: Int) = PendingIntent.getBroadcast(context, code,
        Intent(context, AgendaReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun plan(type: Int, at: Long?, exact: Boolean) {
        val op = operation(type)
        when {
            at == null -> manager.cancel(op)
            exact -> manager.setExactAndAllowWhileIdle(type, at, op)
            else -> manager.setAndAllowWhileIdle(type, at, op)
        }
    }

    private companion object {
        const val CHANNEL = "agenda"
        val lock = Any()
    }
}
