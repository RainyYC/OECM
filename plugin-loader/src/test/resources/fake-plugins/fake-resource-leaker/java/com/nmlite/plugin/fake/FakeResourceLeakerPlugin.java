/*
 * fake-resource-leaker — 泄漏防线的验证载体（§6.3 的"受管资源工厂"）。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 它验证的是什么（这条必须有，否则这个插件就只是"申请了资源"而已）
 * ────────────────────────────────────────────────────────────────────────────
 * §6.3 的原话：真正泄漏的是【线程与监听器】，不是类本身；
 * 故 CoreContext 只暴露受管资源工厂，onStop 时核心【强制】回收该插件名下全部资源。
 *
 * "强制回收"必须能被观测到，否则它只是文档上的一句话。本插件的做法是
 * 让周期任务每跳一次就自增一个计数器，于是：
 *
 *   核心正确回收 → onStop 之后 ticks 停住
 *   核心漏了回收 → onStop 之后 ticks 继续涨，直到 JVM 退出
 *
 * ⚠️ 为什么必须用【周期任务 + 计数器】而不是"线程数"：
 *    线程数是一个全局量，别的测试、Gradle worker、GC 线程都在动它；
 *    断言"线程数回到 X"会因为无关的噪声随机失败。
 *    计数器只属于本插件，它停住 = 这个插件名下的执行器确实被关掉了，
 *    因果链最短，不受任何外部噪声影响。
 *
 * ⚠️ 本插件【不】自己调 shutdown / cancel：ManagedExecutor 接口刻意不暴露
 *    底层 ExecutorService（plugin-api 的注释写明这是"不主动递刀"的一部分）。
 *    所以它做不到、也不该做。测试要验的正是"不靠插件自觉"。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CoreContext;
import com.nmlite.plugin.ManagedExecutor;
import com.nmlite.plugin.ManagedTask;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;

public final class FakeResourceLeakerPlugin extends FakePluginBase {

    /** 周期任务的间隔。够短以便测试在秒级内观察到心跳，又够长以免刷爆 CPU。 */
    private static final Duration PERIOD = Duration.ofMillis(50);

    private final AtomicLong ticks = new AtomicLong(0);

    /** 申请到的受管资源句柄：记录它们的 resourceKind，供测试断言"确实拿到了受管资源"。 */
    private ManagedExecutor executor;
    private ManagedTask periodicTask;

    public FakeResourceLeakerPlugin() {
        super("fake-resource-leaker", "1.0.0", Collections.emptyList(), Collections.emptyList());
    }

    @Override
    protected void onStarted() {
        CoreContext ctx = fakeContext();

        // ① 一个受管执行器 + 一个周期任务（心跳源）。
        //    刻意申请【两个】执行器：单资源回收的实现会漏掉第二个，
        //    而只申请一个的话"遍历全部资源"与"只关第一个"这两种实现都能通过。
        executor = ctx.newExecutor("fake-leaker-heartbeat");
        periodicTask = executor.scheduleAtFixedRate(Duration.ZERO, PERIOD, new Runnable() {
            @Override
            public void run() {
                long n = ticks.incrementAndGet();
                // 心跳写进观测通道：测试在 onStop 之后间隔读取，看它是否停住。
                probe("ticks", Long.toString(n));
            }
        });

        ManagedExecutor second = ctx.newExecutor("fake-leaker-second");
        second.submit(new Runnable() {
            @Override
            public void run() {
                probe("secondExecutorRan", "true");
            }
        });

        probe("executorKind", executor.getResourceKind());
        probe("taskKind", periodicTask.getResourceKind());
        probe("executorsRequested", "2");
    }

    /**
     * ⚠️ 这里【刻意什么都不做】。
     *
     * 若本插件在 onStop 里自己收尾，测试就变成"验插件作者是否守规矩"，
     * 而 §6.3 的论点是"这条防线不能靠插件自觉"。留空是为了让
     * "onStop 后心跳停止"这件事【只能】由核心的强制回收来解释。
     */
    @Override
    protected void onStopped() {
        probe("pluginOwnCleanup", "none");
    }

    // ── 供测试读取的观测入口（不必反射字段）──────────────────────────────────

    /** 心跳跳数。核心若正确回收，onStop 之后本值必须停住。 */
    public long ticks() {
        return ticks.longValue();
    }
}
