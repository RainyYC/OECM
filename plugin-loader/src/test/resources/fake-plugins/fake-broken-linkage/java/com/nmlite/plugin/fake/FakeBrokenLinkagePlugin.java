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
 *
 * ⚠️ 触发点必须是【构造器】，不能是 onLoaded()（这里曾写错过，见 HANDOFF 4.1 根因 A）：
 *    ServiceLoader.next() 只做【实例化】，不调用任何生命周期方法。
 *    若把 AbsentHelper.bootstrap() 放在 onLoaded() 里，本插件会被【成功实例化】，
 *    退化成"只是一个 onLoad 会炸的插件"——加载器「坏 jar 不拖垮核心」与
 *    「Error 家族 catch Exception 接不住」两条断言都会变成假绿。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.fake.missing.AbsentHelper;

public final class FakeBrokenLinkagePlugin extends FakePluginBase {

    public FakeBrokenLinkagePlugin() {
        super("fake-broken-linkage", "1.0.0", java.util.Collections.emptyList(), java.util.Collections.emptyList());

        // ⚠️ 刻意在【实例化期】就触发，而不是等到 onLoad/onStart。
        //
        //    理由：实例化失败发生在 ServiceLoader 的迭代阶段（next() 内部），
        //    加载器此时还没有任何"这个插件"的上下文（连 id 都不知道）。
        //    这正是最难的容错场景——加载器必须能把它归到"某个 jar 坏了"
        //    而不是"整个扫描失败"。若挪到 onLoad，就变成"已知 id 的插件
        //    回调失败"，难度低得多，且 Error 会晚于实例化才出现。
        //
        //    AbsentHelper 只在编译期可见（_shared/java-stub/），故这条
        //    invokestatic 在运行期解析失败 → NoClassDefFoundError（Error 家族）。
        AbsentHelper.bootstrap();
    }
}
