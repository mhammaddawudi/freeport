package io.github.mhammaddawudi.freeport.core.configs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigRatingTest {
    @Test
    fun `a config that cannot upload ranks behind a slower one that can`() {
        assertTrue(ConfigTester.rated(2_000, sends = false) < ConfigTester.rated(800, sends = true))
        assertEquals(800, ConfigTester.rated(800, sends = true))
    }
}
