package vip.traerelay.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只验证纯逻辑：设备号、积分解析、倍率解析与生效算法。不访问网络。 */
class AccountLogicTest {

    @Test
    fun checkinDeviceIdIsStableAndInRange() {
        val id = AccountApi.checkinDeviceId("123456")
        assertEquals(id, AccountApi.checkinDeviceId("123456"))
        assertEquals(15, id.length)
        val n = id.toLong()
        assertTrue(n in 100000000000000L until 1000000000000000L)
    }

    @Test
    fun checkinDeviceIdDiffersPerUser() {
        assertNotEquals(AccountApi.checkinDeviceId("a"), AccountApi.checkinDeviceId("b"))
    }

    @Test
    fun creditsPreferRemainingOverTotal() {
        // 剩余量优先；总量（total_amount）不是余额，把 1234.5 当积分是错的。
        val root = JSONObject(
            """{"usage_summary":{"total_amount":1234.5,"consumed_amount":34.5,
               "remaining_amount":1200,"available_amount":1100}}"""
        )
        assertEquals(1200.0, AccountApi.parseCredits(root)!!, 0.0001)
    }

    @Test
    fun creditsUseTotalMinusConsumedWhenRemainingMissing() {
        val root = JSONObject("""{"usage_summary":{"total_amount":1234.5,"consumed_amount":34.5}}""")
        assertEquals(1200.0, AccountApi.parseCredits(root)!!, 0.0001)
    }

    @Test
    fun creditsClampNegativeToZero() {
        val root = JSONObject("""{"usage_summary":{"total_amount":10,"consumed_amount":50}}""")
        assertEquals(0.0, AccountApi.parseCredits(root)!!, 0.0001)
    }

    @Test
    fun creditsFromEntitlementPacks() {
        val future = System.currentTimeMillis() / 1000 + 86400
        val root = JSONObject(
            """{"user_entitlement_pack_list":[
                 {"entitlement_base_info":{"quota":{"credits_limit":500},"end_time":$future},
                  "usage":{"credits_amount":120}},
                 {"entitlement_base_info":{"quota":{"credits_limit":300},"end_time":$future}},
                 {"entitlement_base_info":{"quota":{"credits_limit":100}},"expire_time":1000}
               ]}"""
        )
        // 380 + 300，过期的 100 不算
        assertEquals(680.0, AccountApi.parseCredits(root)!!, 0.0001)
    }

    @Test
    fun creditsFallbackToRemaining() {
        val root = JSONObject("""{"data":{"cn_credits_remain_info":{"ide_credits":88}}}""")
        assertEquals(88.0, AccountApi.parseCredits(root)!!, 0.0001)
    }

    @Test
    fun creditsMissingReturnsNull() {
        assertNull(AccountApi.parseCredits(JSONObject("""{"foo":"bar"}""")))
    }

    /** 用最小目录结构喂给 Catalog.parse，验证 display_contact_config 的解析结果。 */
    private fun caps(dccJson: String): ModelCaps {
        val config = JSONObject()
            .put("config_name", "test-model")
            .put("config_switch", true)
            .put("config_source", 1)
            .put("display_contact_config", dccJson)
            .put(
                "model_detail_list",
                JSONArray().put(JSONObject().put("model_name", "test-model__dev").put("raw_chat_function", "chat_v3"))
            )
        val root = JSONObject().put(
            "data",
            JSONObject()
                .put("config_info_list", JSONArray().put(config))
                .put("agents", JSONArray())
        )
        val list = Catalog.parse(root, "chat_v3")
        if (list.size != 1) throw AssertionError("expected 1 model, got ${list.size}")
        return list[0]
    }

    @Test
    fun rateParsesBaseAndMember() {
        val c = caps(
            """{"consumption_rate":{"data":{"rate":0.4}},
               "discount":{"data":{"consumption_rate":0.2,"member_discount":50}}}"""
        )
        assertEquals(0.4, c.rateBase, 0.0001)
        assertEquals(0.2, c.rateMember, 0.0001)
        assertEquals(50.0, c.memberDiscountOff, 0.0001)
    }

    @Test
    fun rateParsesOffPeakWindows() {
        val c = caps(
            """{"consumption_rate":{"data":{"rate":0.16}},
               "activity_discount":{"data":{"current":{"discount_type":"off_peak",
               "before_consumption_rate":0.16,"consumption_rate":0.08},
               "off_peak":{"time_windows":[{"weekdays":[1,2,3,4,5],"start_minute":0,"end_minute":480}]}}}}"""
        )
        assertEquals(0.08, c.rateActivity, 0.0001)
        assertEquals(0.16, c.rateActivityBefore, 0.0001)
        assertEquals("off_peak", c.activityType)
        assertEquals(1, c.offPeakWindows.size)
        assertEquals(480, c.offPeakWindows[0].endMinute)
    }

    @Test
    fun rateViewFreeUserOutsideWindowKeepsOriginal() {
        val c = caps(
            """{"consumption_rate":{"data":{"rate":0.16}},
               "activity_discount":{"data":{"current":{"discount_type":"off_peak",
               "before_consumption_rate":0.16,"consumption_rate":0.08},
               "off_peak":{"time_windows":[{"weekdays":[1,2,3,4,5],"start_minute":0,"end_minute":60}]}}}}"""
        )
        // 2026-01-01 12:00 北京时间（周四），不在 0:00-1:00 窗口
        val at = 1767240000000L
        val v = Catalog.rateView(c, 0, at)
        assertEquals(0.16, v.rate, 0.0001)
        assertEquals("", v.tag)
    }

    @Test
    fun rateViewMemberGetsMemberPrice() {
        val c = caps(
            """{"consumption_rate":{"data":{"rate":0.4}},
               "discount":{"data":{"consumption_rate":0.2,"member_discount":50}}}"""
        )
        val member = Catalog.rateView(c, 1)
        assertEquals(0.2, member.rate, 0.0001)
        assertTrue(!member.teaser)
        val free = Catalog.rateView(c, 0)
        assertEquals(0.4, free.rate, 0.0001)
        assertTrue(free.teaser)
    }

    @Test
    fun rateLabelMarksMissingUpstream() {
        val label = Catalog.rateLabel(ModelCaps(), 0)
        assertTrue(label.contains("上游未提供"))
    }

    // ---------------- v0.23 请求设备 ----------------

    @Test
    fun validIdAcceptsUpstreamNumericIds() {
        assertTrue(RequestDevice.validId("7212345678901234567"))
        assertTrue(RequestDevice.validId("1"))
    }

    @Test
    fun validIdRejectsUuidsEmptyAndAllZero() {
        // 旧实现把 UUID / 机器码当设备 ID，这些都必须被判为无效
        assertFalse(RequestDevice.validId(""))
        assertFalse(RequestDevice.validId("8f2b1c3d-4e5f-4a6b-8c9d-0e1f2a3b4c5d"))
        assertFalse(RequestDevice.validId("0"))
        assertFalse(RequestDevice.validId("0000000"))
        // 超过 20 位
        assertFalse(RequestDevice.validId("123456789012345678901"))
        // 含非数字
        assertFalse(RequestDevice.validId("12345a"))
    }

    @Test
    fun headersNoLongerFallBackToMachineId() {
        val cfg = Config()
        val a = Account().apply { machineId = "machine-abc"; deviceId = "" }
        val h = Upstream.ideHeaders(a, cfg, sse = false)
        // v0.23：不再用机器码回退，空设备 ID 就发空值
        assertEquals("", h["x-device-id"])
        assertEquals("machine-abc", h["x-machine-id"])
        // v0.22：IDE 请求带客户端 User-Agent
        assertEquals("TraeClient/TTNet", h["User-Agent"])
    }

    @Test
    fun headersUseRegisteredDeviceId() {
        val cfg = Config()
        val a = Account().apply { machineId = "machine-abc"; deviceId = "7212345678901" }
        val h = Upstream.ideHeaders(a, cfg, sse = false)
        assertEquals("7212345678901", h["x-device-id"])
    }

    @Test
    fun accountPersistsRequestDeviceProfile() {
        val a = Account().apply {
            deviceId = "7212345678901"
            requestDevice = org.json.JSONObject()
                .put("deviceId", "7212345678901")
                .put("installId", "9988776655")
                .put("activated", true)
        }
        val roundTrip = Account.fromJson(a.toJson())
        assertEquals("7212345678901", roundTrip.requestDevice.optString("deviceId"))
        assertTrue(roundTrip.requestDevice.optBoolean("activated"))
    }
}
