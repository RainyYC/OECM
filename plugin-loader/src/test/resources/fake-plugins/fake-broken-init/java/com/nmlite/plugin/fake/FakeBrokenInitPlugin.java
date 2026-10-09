/*
 * fake-broken-init — 静态初始化器抛异常（ExceptionInInitializerError）。
 *
 * 用途：第三种"坏"法，且与另外两种的失败形态都不同：
 *   - fake-broken-class  ：ServiceLoader 迭代期 TypeNotPresentException
 *   - fake-broken-linkage：实例化期 NoClassDefFoundError
 *   - fake-broken-init   ：类初始化期 ExceptionInInitializerError
 *
 * ⚠️ 三种都是 Error 家族或包装 Error，且都发生在【加载器还来不及构造插件对象】的阶段。
 *    这是"坏 jar 不拖垮核心"最容易漏的一角：一旦加载器把整轮扫描放在一个 try 里，
 *    任意一个都会让其余插件全部装不上。
 *
 * ⚠️ 与另外两个不同的是：本插件的类【能加载】，只是初始化失败。
 *    加载器若用 `Class.forName(name)`（不带 initialize 参数）探测类是否存在，
 *    会得到"类存在"的结论，然后在真正实例化时才炸——这个时序差异
 *    是"先探测再实例化"这种优化写法必须处理的分支。
 */
package com.nmlite.plugin.fake;

public final class FakeBrokenInitPlugin extends FakePluginBase {

    static {
        // 静态初始化器在【第 0 次主动使用】本类时执行。
        // 用显式的 Error 而不是 RuntimeException：确保它是 Error 家族，
        // 从而暴露"只 catch Exception"的容错实现。
        if (Boolean.parseBoolean("true")) {
            throw new ExceptionInInitializerError(
                    "fake-broken-init 刻意在静态初始化器中失败（测试载体，见 FAKE-PLUGINS.md）");
        }
    }

    public FakeBrokenInitPlugin() {
        super("fake-broken-init", "1.0.0", java.util.Collections.emptyList(), java.util.Collections.emptyList());
    }
}
