package io.github.mhammaddawudi.freeport.core.subs

import io.github.mhammaddawudi.freeport.core.configs.ShareLink
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubsModelTest {

    private val vless = "vless://0b2f4c3e-1d2a-4b5c-8d9e-0f1a2b3c4d5e@example.com:443?type=ws&security=tls&sni=example.com&path=%2Fws#My%20Server%20DE"

    @Test
    fun usageHeaderIsRead() {
        val usage = SubUsage.parse("upload=100; download=2000; total=10737418240; expire=1796433437")!!
        assertEquals(2100, usage.used)
        assertEquals(10737418240, usage.total)
        assertEquals(1796433437, usage.expire)
    }

    @Test
    fun missingUsageHeaderIsNull() {
        assertNull(SubUsage.parse(null))
        assertNull(SubUsage.parse("nonsense"))
    }

    @Test
    fun configIsNamedByItsFragment() {
        val link = ShareLink.parse(vless)!!
        assertEquals("My Server DE", UserConfig.nameOf(link))
    }

    @Test
    fun subscriptionAddressIsRecognised() {
        assertTrue(SubFetcher.isSubscriptionUrl("https://s1.pxnelsub.com/sub/djMsMTMzMDg5LDE3OTY0MzM0Mzc.jMVL0i"))
        assertFalse(SubFetcher.isSubscriptionUrl(vless))
        assertFalse(SubFetcher.isSubscriptionUrl("hello"))
    }

    @Test
    fun stateSurvivesJson() {
        val config = UserConfig.of(ShareLink.parse(vless)!!, "abc").copy(delayMs = 320, kbps = 900)
        val state = SubsState(
            subscriptions = listOf(Subscription("abc", "Plan", "https://example.com/sub", usage = SubUsage(1, 2, 3, 4))),
            configs = listOf(config, config.copy(raw = vless.replace("example.com:443", "other.com:443"), delayMs = UserConfig.FAILED)),
            selected = config.key,
        )
        val back = SubsState.fromJson(JSONObject(state.toJson().toString()))
        assertEquals(state.subscriptions, back.subscriptions)
        assertEquals(state.configs.map { it.toJson().toString() }, back.configs.map { it.toJson().toString() })
        assertEquals(config.key, back.selected)
        assertTrue(back.configs[1].failed)
    }
}
