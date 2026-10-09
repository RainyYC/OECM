/*
 * fake-broken-linkage — 编译期可解析、运行期不可解析（NoClassDefFoundError）。
 *
 * 用途：验证加载器对 Error（不是 Exception）的容错。
 *
 * §6.3 要求"坏 jar 单独标记 DISABLED + 原因，不拖垮核心"。这里最容易被漏掉的是：
 *   NoClassDefFoundError / ExceptionInInitializerError 都继承自 Error，
 *   `catch (Exception e)` 接不住它们。若加载器只 catch Exception，
 *   一个坏 jar 就会让整轮目录扫描中断——其余插件全部装不上，
 *   而日志里只有一条 Error 堆栈，看不出"是这一个 jar 的错"。
 *
 * 本插件的字节码由 AbsentHelper 的【编译期桩】支撑，但该桩留在
 * `_shared/java-stub/`、不打进 jar，故运行期必然 NoClassDefFoundError。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CoreContext;
import com.nmlite.plugin.fake.missing.AbsentHelper;

public final class FakeBrokenLinkagePlugin extends FakePluginBase {

    public FakeBrokenLinkagePlugin() {
        super("fake-broken-linkage", "1.0.0", java.util.Collections.emptyList(), java.util.Collections.emptyList());
    }

    /**
     * ⚠️ 刻意在【实例化期】就触发，而不是等到 onStart。
     *
     *    理由：实例化失败发生在 ServiceLoader 的迭代阶段，加载器此时还没有
     *    任何"这个插件"的上下文（连 id 都不知道）。这正是最难的容错场景——
     *    加载器必须能把它归到"某个 jar 坏了"而不是"整个扫描失败"。
     *    若挪到 onStart，就变成"已知 id 的插件启动失败"，难度低得多。
     */
    @Override
    protected void onLoaded(CoreContext context) {
        AbsentHelper.bootstrap();
    }
}
