package app.pillion

import app.pillion.core.DashHelperLaunchConfig
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DashHelperLaunchConfigTest {
    private val original = DashHelperLaunchConfig(60, 960, 480)
    private val instance = "instance-a"
    private val record = original.record(instance)

    @Test fun unchangedLaunchSettingsReuseTheSameHelper() {
        assertTrue(DashHelperLaunchConfig(60, 960, 480).matches(record, instance))
    }

    @Test fun qualityOrGeometryChangeRequiresNewHelper() {
        assertFalse(original.copy(quality = 80).matches(record, instance))
        assertFalse(original.copy(width = 1200).matches(record, instance))
        assertFalse(original.copy(height = 600).matches(record, instance))
    }

    @Test fun missingUnknownOrStaleInstanceRecordCannotAuthorizeReuse() {
        assertFalse(original.matches(null, instance))
        assertFalse(original.matches("invalid", instance))
        assertFalse(original.matches(record, "instance-b"))
    }
}
