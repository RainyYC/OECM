/*
 * OECM — plugin-loader
 * 假插件观测辅助
 *
 * ⚠️⚠️ 【核心约束：测试不得直接引用插件类，必须用"加载器持有的那个 Class"】
 *
 *  测试代码**不能**写 `Class.forName("fakeplugin.fake_simple")`，也不能 import 它。
 *  那样插件类会被**测试自己的** ClassLoader 加载，而加载器给它建的是另一个
 *  URLClassLoader。于是存在两份 Class 对象：`isInstance` 为假、静态字段各看各的。
 *  症状是测试断言"插件没被加载/没有回调"——而实际上一切正常。
 *
 *  正确的观测入口是 [Plugin] **实例**本身（由加载器交出），它的
 *  `javaClass` 就是"加载器那一份"。所有静态探针都从它取。
 *
 * ⚠️ 【为什么观测要在卸载**之前**抓取实例引用】
 *  插件卸载后，它专属的 ClassLoader 被关闭、加载器里的引用被清空——
 *  此时**没有任何合法途径**再拿到它的 Class。所以测试的写法必须是：
 *      val inst = loader.pluginInstanceForTest("x")   // 卸载前抓
 *      ... unload ...
 *      inst.javaClass.getField("ON_STOP_COUNT").getInt(null)   // 卸载后仍可读
 *  实例引用活在测试的局部变量里，故卸载不影响读它（这正是"验证卸载后状态"
 *  唯一可行的手段）。本对象把这个模式封装成 [Snapshot]。
 */
package com.oecm.plugin.loader.testkit

import com.oecm.plugin.Plugin

/**
 * 在卸载前抓取的一个插件实例的快照句柄。
 *
 * 它**故意持有**实例引用：卸载会关闭 ClassLoader，但已加载的类在
 * 仍有强引用时依然可用（Java 类卸载的前提是类与加载器都不可达）。
 * 这条性质让我们能在卸载之后断言"onStop 被调用过几次"、
 * "受管执行器确实拒绝提交"。
 *
 * ⚠️ 反过来说：**持有它会阻止该插件类被真正回收**。故它是测试专用手段，
 *    生产代码里不能这样写（本类只存在于 loaderTest source set）。
 */
class FakePluginSnapshot(
    private val instance: Plugin,
) {
    private val cls: Class<*> = instance.javaClass

    fun listField(name: String): List<String> {
        val v = cls.getField(name).get(null)
        return (v as? List<*>)?.map { it.toString() } ?: emptyList()
    }

    fun intField(name: String): Int = cls.getField(name).getInt(null)

    fun stringField(name: String): String? = cls.getField(name).get(null) as? String

    /**
     * 调用实例上的一个无参 boolean 探针方法。
     *
     * ⚠️ 用 `getMethod`（公开方法）而非 `getDeclaredMethod`：后者需要
     *    setAccessible(true)，而跨 ClassLoader 的反射在模块边界上会失败。
     *    故此处的探针方法都必须是 public 的（假插件模板保证这点）。
     */
    fun callBoolean(name: String): Boolean = cls.getMethod(name).invoke(instance) as Boolean

    /** 插件持有的 CoreContext（探针方法 context() 返回的那个）。 */
    fun context(): com.oecm.plugin.CoreContext =
        cls.getMethod("context").invoke(instance) as com.oecm.plugin.CoreContext

    /**
     * 插件持有的**受管执行器**（核心交给它的那个，不是插件自己实现的）。
     *
     * ⚠️⚠️ 【为什么需要这个句柄，而不能用 [callBoolean] 去问插件】
     *   [callBoolean] 调用的是**插件类自己的**方法，方法体里 new 的匿名 Runnable
     *   （`PluginClass$2`）属于插件的 ClassLoader。卸载/核心 shutdown 之后 ClassLoader 已关，
     *   若那个匿名类此前**从未被加载过**，这次调用会去加载它 → `NoClassDefFoundError`
     *   （它只在"卸载前已经调过一次同方法"的情况下侥幸能过）。
     *
     *   而这个句柄指向的是**核心侧**的对象（ManagedExecutor 的实现在 plugin-loader 模块，
     *   接口在 plugin-api），它的类由核心的 ClassLoader 加载，与插件 ClassLoader 的关闭无关。
     *   故对它的断言是"关后仍可观测核心侧事实"的正确形态——
     *   也正因此，"资源是否被回收"只能落在核心侧（§6.3）。
     */
    fun managedExecutor(): com.oecm.plugin.ManagedExecutor =
        cls.getMethod("executor").invoke(instance) as com.oecm.plugin.ManagedExecutor

    /** 插件实例（供需要直接交互的场景）。 */
    fun plugin(): Plugin = instance
}

/** 测试辅助。 */
object FakePlugins {
    /** 抓一个当前已装载插件实例的快照；未装载则 null。 */
    fun snapshot(
        loader: com.oecm.plugin.loader.PluginLoader,
        id: String,
    ): FakePluginSnapshot? = loader.pluginInstanceForTest(id)?.let { FakePluginSnapshot(it) }

    /**
     * 等待条件成立，带超时。
     *
     * ⚠️ 超时后**抛出**而不是静默返回：静默返回会让后续断言看到"中途状态"，
     *    于是测试偶发失败、且失败信息指向被测代码而非超时本身——最难查的一类。
     */
    fun awaitTrue(
        timeoutMillis: Long = 3000,
        description: String = "条件",
        check: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (check()) return
            Thread.sleep(5)
        }
        throw AssertionError("等待超时（${timeoutMillis}ms）：$description 始终不成立")
    }
}
