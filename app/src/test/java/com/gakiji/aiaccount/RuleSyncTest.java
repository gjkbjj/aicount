package com.gakiji.aiaccount;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class RuleSyncTest {
    private Context context;
    private byte[] data;
    private String sig;

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        Cloud.prefs(context).edit().clear().putBoolean("capture",true).putBoolean(RuleSync.AUTO,false).commit();
        RuleSync.cache(context).edit().clear().commit();
        Rules.current = Rules.EMPTY;
        data = RuleFixture.read("rules.json");
        sig = new String(RuleFixture.read("rules.sig"),StandardCharsets.US_ASCII).strip();
    }

    @After public void reset() { Rules.current = Rules.EMPTY; }

    @Test public void firstInstallAndTamperProtection() throws Exception {
        List<String> page = List.of("支付成功","实付金额","6.72","商家名称","示例");
        assertNull(Bill.parse(Bill.WECHAT,page));
        assertFalse(BillService.anyAllowed(context));
        RuleSync.install(context,data,sig,false);
        assertFalse(BillService.anyAllowed(context));
        RuleSync.install(context,data,sig,true);
        assertNotNull(Bill.parse(Bill.WECHAT,page));
        assertTrue(BillService.anyAllowed(context));
        assertFalse(RuleSync.rollback(context));
        var active = Rules.current;
        var cached = RuleSync.cache(context).getString("active","");
        assertTrue(cached.startsWith(sig));
        data[0] ^= 1;
        assertThrows(SecurityException.class, () -> RuleSync.install(context,data,sig,true));
        assertSame(active,Rules.current);
        assertEquals(cached,RuleSync.cache(context).getString("active",""));
    }

    @Test public void newSourceIsOptInAndUsesDownloadedRules() throws Exception {
        JSONObject json = new JSONObject(new String(data,StandardCharsets.UTF_8));
        var extra = new JSONObject(json.getJSONArray("sources").getJSONObject(0).toString());
        extra.put("package","org.example.wallet").put("name","示例钱包");
        extra.getJSONObject("aliases").put("已退回","已退款");
        json.getJSONArray("sources").put(extra);
        Rules.current=Rules.decode(json.toString().getBytes(StandardCharsets.UTF_8));
        String pkg = "org.example.wallet";
        assertFalse(BillService.allowed(context,pkg));
        Cloud.prefs(context).edit().putBoolean(Rules.current.sources.get(pkg).key(),true)
                .putBoolean(Bill.WECHAT,false).commit();
        assertTrue(BillService.allowed(context,pkg));
        assertFalse(BillService.allowed(context,Bill.WECHAT));
        assertTrue(BillService.allowed(context,Bill.ALIPAY));
        assertTrue(Bill.parse(pkg,List.of("示例-退款","+1.00","退款状态","已退回",
                "退款时间","2026年12月6日 19:21:36","退款方式","零钱")).refund());
    }

    @Test public void rollbackChecksSignatureAndDisablesAutomaticUpdates() throws Exception {
        RuleSync.install(context,data,sig,true);
        var cache=RuleSync.cache(context);
        var version=Rules.current.version;
        var next=new JSONObject(new String(data,StandardCharsets.UTF_8)).put("version","9999.01.01.1");
        Rules.current=Rules.decode(next.toString().getBytes(StandardCharsets.UTF_8));
        cache.edit().putString("previousVersion",version).putString("previous","bad").commit();
        assertFalse(RuleSync.rollback(context));
        cache.edit().putString("previous",cache.getString("active","")).commit();
        Cloud.prefs(context).edit().putBoolean(RuleSync.AUTO,true).commit();
        assertTrue(RuleSync.rollback(context));
        assertEquals(version,Rules.current.version);
        assertFalse(Cloud.prefs(context).getBoolean(RuleSync.AUTO,true));
        assertFalse(RuleSync.rollback(context));
        assertTrue(Rules.compare("2026.12.16.10","2026.12.16.9")>0);
        assertThrows(IllegalArgumentException.class, () ->
                Rules.decode(next.put("engine",99).toString().getBytes(StandardCharsets.UTF_8)));
    }
}
