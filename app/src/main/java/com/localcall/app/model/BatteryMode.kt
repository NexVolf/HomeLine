package com.localcall.app.model

enum class BatteryMode(
    val title: String,
    val description: String
) {
    FAST(
        title = "Fast",
        description = "5s heartbeat always and multicast active while screen is on"
    ),
    BALANCED(
        title = "Balanced",
        description = "5s screen on, 30s screen off, 60s in Doze (recommended)"
    ),
    ECO(
        title = "Eco",
        description = "60s heartbeat when screen is off; refreshes discovery when app opens"
    );

    companion object {
        fun fromStored(value: String?): BatteryMode =
            entries.firstOrNull { it.name == value } ?: BALANCED
    }
}
