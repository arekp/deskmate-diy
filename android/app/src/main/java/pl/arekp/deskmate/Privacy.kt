package pl.arekp.deskmate

import android.content.Context

object Privacy {
    @Volatile private var blocked = false

    fun active(context: Context): Boolean = blocked || try {
        context.getSharedPreferences("sensor_policy", Context.MODE_PRIVATE).getBoolean("private", false)
    } catch (e: RuntimeException) {
        DiagLog.e("Prywatność", "Nie można odczytać trybu", e)
        true
    }

    fun set(context: Context, enabled: Boolean): Boolean {
        blocked = true
        val saved = try {
            context.getSharedPreferences("sensor_policy", Context.MODE_PRIVATE)
                .edit().putBoolean("private", enabled).commit()
        } catch (e: RuntimeException) {
            DiagLog.e("Prywatność", "Nie można zapisać trybu", e)
            false
        }
        if (saved) blocked = enabled
        return saved
    }
}
