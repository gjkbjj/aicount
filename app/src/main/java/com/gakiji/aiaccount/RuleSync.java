package com.gakiji.aiaccount;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;

final class RuleSync {
    static final String AUTO = "rules.auto";
    static final String CHANGE = "rules.changed";
    private static final int JOB = 739104;
    private static final long PERIOD = 6 * 3600_000L;
    private static final String BASE = "https://raw.githubusercontent.com/gjkbjj/aicount/main/rules/";
    private static final String PUBLIC_KEY = "MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAmKps2jreCjXQaOW6ixUU2aH2ANCQChOGZpjnhX/k/A9aoBQkRM/esx66n6goEytT8aOmXVUzlXAIu/1M4MVhLI+BhodzDtds6iRh9tBJAcrnm8/tIAffqWptKayGHqgpohANlsDG+kh/Iv2Jd6K4aDVEiBwMkbjaXnfRaEJR1UiG2vHHJtPbBrG8BQLW24N7IXYiOvHQMDzH/cCx7UOXmzYJiDIs8i6bYeG3dw3wNjpojTp1IeABmgGaq0UazHm4CYJjnd9GriAb9R/3Cum56VaNNaCKuxcQxwWkdX7Q6PGu7Q4S/eaiapJqpktWjOKljTnVmENCys+x/LqkRiq8QTeu+2LXJIQmISsRYLGQSgjCytrKMFcb/M1KO1Pj4cZfnl53W27zY/Ko62gBg67Pbd/7/S7KUjm6dXv81BllRYCHZMjkrV2dTZvUPy7YZ7ZGZz1YZ4AXKKyFGoVIrDHlWNnqjOCB9lnnjcCdOT0edXVonf8K5Ek922G3vt4srfjdAgMBAAE=";
    private static final String CDN = "https://cdn.jsdelivr.net/gh/gjkbjj/aicount@main/rules/";
    private static boolean initialized;
    static final AtomicBoolean busy = new AtomicBoolean();

    static SharedPreferences cache(Context c) {
        return c.getSharedPreferences("verified_rules",Context.MODE_PRIVATE);
    }

    static Rules verify(byte[] data, String sig) throws Exception {
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY))));
        verifier.update(data);
        if (!verifier.verify(Base64.getDecoder().decode(sig.strip()))) throw new SecurityException();
        return Rules.decode(data);
    }

    private static Rules load(String saved) throws Exception {
        if (saved.isEmpty()) return Rules.EMPTY;
        int split = saved.indexOf('\n');
        return verify(saved.substring(split+1).getBytes(StandardCharsets.UTF_8), saved.substring(0,split));
    }

    static synchronized void init(Context c) {
        if (initialized) return;
        initialized = true;
        var p = cache(c);
        try {
            Rules.current = load(p.getString("active",""));
        } catch (Exception invalid) {
            p.edit().putString("result","缓存校验失败，请重新同步").apply();
        }
        schedule(c);
    }

    static void schedule(Context c) {
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (!Cloud.prefs(c).getBoolean(AUTO,true)) jobs.cancel(JOB);
        else if (jobs.getPendingJob(JOB)==null) {
            jobs.schedule(new JobInfo.Builder(JOB,new ComponentName(c,RuleJob.class))
                    .setPersisted(true).setPeriodic(PERIOD)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
        }
    }

    private static byte[] download(String base, String file, int limit) throws IOException {
        var conn = (HttpsURLConnection) new URL(base + file).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            if (conn.getResponseCode()!=200) throw new IOException();
            try (var in=conn.getInputStream()) {
                byte[] bytes=in.readNBytes(limit+1);
                if (bytes.length>limit) throw new IOException();
                return bytes;
            }
        } finally { conn.disconnect(); }
    }

    static void start(Context context, boolean manual, Runnable done) {
        Context c = context.getApplicationContext();
        init(c);
        if ((!manual && (!Cloud.prefs(c).getBoolean(AUTO,true)
                || System.currentTimeMillis()-cache(c).getLong("checked",0)
                < (Rules.current.sources.isEmpty() ? 60_000L : PERIOD-60000)))
                || !busy.compareAndSet(false,true)) {
            if (done!=null) done.run();
            return;
        }
        new Thread(() -> {
            String result;
            try {
                try {
                    result = fetch(c,BASE,manual);
                } catch (Exception unavailable) {
                    // The two raw files may temporarily have different CDN cache ages.
                    result = fetch(c,CDN,manual);
                }
            } catch (IOException e) {
                result = "连接 GitHub 失败，未更新规则";
            } catch (Exception invalid) {
                result = "规则签名、格式或引擎版本不匹配，未更新规则";
            }
            cache(c).edit().putLong("checked",System.currentTimeMillis()).putString("result",result).apply();
            busy.set(false);
            c.getMainExecutor().execute(() -> {
                signal(c);
                if (done!=null) done.run();
            });
        },"rule-sync").start();
    }

    private static String fetch(Context c, String base, boolean manual) throws Exception {
        byte[] data = download(base,"rules.json",Rules.LIMIT);
        String sig = new String(download(base,"rules.sig",1024),StandardCharsets.US_ASCII).strip();
        return install(c,data,sig,manual);
    }

    static synchronized String install(Context c, byte[] data, String sig, boolean manual) throws Exception {
        Rules next = verify(data,sig);
        String signed = sig.strip()+"\n"+new String(data,StandardCharsets.UTF_8);
        if (!manual && !Cloud.prefs(c).getBoolean(AUTO,true)) return "已关闭自动同步";
        var p=cache(c);
        String version=Rules.current.version;
        if (Rules.compare(next.version,p.getString("highest",version))<0 || Rules.compare(next.version,version)<0)
            return "远端版本较旧，未更新规则";
        long now=System.currentTimeMillis();
        if (version.equals(next.version)) {
            p.edit().putLong("synced",now).apply();
            return "已是最新版本";
        }
        String previous = version.isEmpty() ? "" : p.getString("active","");
        if (!p.edit().putString("previous",previous).putString("previousVersion",version)
                .putString("active",signed).putString("highest",next.version).putLong("synced",now).commit())
            return "保存失败，未更新规则";
        Rules.current=next;
        return "已更新至 " + next.version;
    }

    static synchronized boolean rollback(Context c) {
        if (busy.get()) return false;
        var p=cache(c);
        try {
            String previous=p.getString("previous","");
            if (previous.isEmpty()) return false;
            Rules target=load(previous);
            if (!target.version.equals(p.getString("previousVersion",""))
                    || Rules.compare(target.version,Rules.current.version)>=0) return false;
            if (!p.edit().putString("active",previous).remove("previous").remove("previousVersion")
                    .putString("result","已回退至 " + target.version).commit()) return false;
            Rules.current=target;
            Cloud.prefs(c).edit().putBoolean(AUTO,false).apply();
            schedule(c);
            signal(c);
            return true;
        } catch (Exception invalid) { return false; }
    }

    private static void signal(Context c) {
        Cloud.prefs(c).edit().putLong(CHANGE,System.currentTimeMillis()).apply();
        BillService.changed(c);
    }
}
