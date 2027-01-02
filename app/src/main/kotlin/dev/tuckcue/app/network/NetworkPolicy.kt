package dev.tuckcue.app.network

/** OFFLINE makes no request. LOCAL fetches public pages only. CLOUD may also send approved text to AI. */
enum class NetworkMode { OFFLINE, LOCAL, CLOUD }

enum class Purpose { PAGE, METADATA, IMAGE, AI }

enum class Connection { NONE, METERED, UNMETERED }

enum class Gate { OPEN, OFFLINE_MODE, NOT_CLOUD_MODE, NO_NETWORK, METERED }

/** The one decision about whether TuckCue may use the network at all, asked before every request. */
object NetworkPolicy {
    fun check(purpose: Purpose, mode: NetworkMode, wifiOnly: Boolean, connection: Connection): Gate = when {
        mode == NetworkMode.OFFLINE -> Gate.OFFLINE_MODE
        purpose == Purpose.AI && mode != NetworkMode.CLOUD -> Gate.NOT_CLOUD_MODE
        connection == Connection.NONE -> Gate.NO_NETWORK
        wifiOnly && connection != Connection.UNMETERED -> Gate.METERED
        else -> Gate.OPEN
    }
}
