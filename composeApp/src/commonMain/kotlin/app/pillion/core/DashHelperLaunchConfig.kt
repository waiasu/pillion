package app.pillion.core

/** Only the values fixed at Helper process launch, plus the authenticated instance identity. */
data class DashHelperLaunchConfig(val quality: Int, val width: Int, val height: Int) {
    fun record(instanceDigest: String): String = "1\n$instanceDigest\n$quality\n$width\n$height\n"

    fun matches(saved: String?, instanceDigest: String): Boolean =
        saved != null && saved == record(instanceDigest)
}
