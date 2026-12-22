package pl.arekp.deskmate.media

import java.net.URI

internal fun stationUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
        (uri.port == -1 || uri.port in 1..65535) && uri.fragment == null
}.getOrDefault(false)

internal enum class Launch { NONE, FACE, NOTIFY, START }

internal fun deskLaunch(
    enabled: Boolean, privacy: Boolean, unlocked: Boolean, foreground: Boolean, dedicated: Boolean,
): Launch = when {
    !enabled || privacy -> Launch.NONE
    !unlocked -> Launch.NOTIFY
    foreground -> Launch.FACE
    dedicated -> Launch.START
    else -> Launch.NOTIFY
}

internal class PlaybackPolicy {
    var talking = false
    var percent = 60
    val volume get() = percent / 100f * if (talking) 0.15f else 1f

    fun resume(last: String?, saved: Collection<String>, consent: Boolean, allowed: Boolean) =
        last?.takeIf { consent && allowed && it in saved && stationUrl(it) }
}
