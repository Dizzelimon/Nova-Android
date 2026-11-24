package com.example.nova

internal object CascadePolicy {
    fun effective(previous: WhitelistDetector.Mode?, observed: WhitelistDetector.Mode?): WhitelistDetector.Mode? {
        if (observed == null) return previous
        if (observed == WhitelistDetector.Mode.INCONCLUSIVE &&
            (previous == WhitelistDetector.Mode.NORMAL || previous == WhitelistDetector.Mode.WHITELIST)) return previous
        return observed
    }

    fun transports(mode: WhitelistDetector.Mode?, legacy: List<String>): List<String> = when (mode) {
        WhitelistDetector.Mode.NORMAL -> listOf("ru", "masque", "opera", "tor")
        WhitelistDetector.Mode.WHITELIST -> listOf("ru-cdn", "turn", "dns")
        WhitelistDetector.Mode.OFFLINE, WhitelistDetector.Mode.CAPTIVE_PORTAL -> emptyList()
        else -> legacy
    }
}
