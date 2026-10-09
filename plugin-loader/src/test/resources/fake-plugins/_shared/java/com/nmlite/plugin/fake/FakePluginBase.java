/*
 * NMLite — 假插件公共基类
 *
 * ⚠️ 本文件位于 `_shared/`，会被【原样复制编译进每一个假插件 jar】。
 *    它刻意【不】放在测试类路径上：若它由父加载器加载，插件 jar 里的同名类
 *    就永远用不上，"每插件独立 ClassLoader"这件事就测不出来了。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 为什么假插件用 Java 写，而不是 Kotlin
 * ────────────────────────────────────────────────────────────────────────────
 * 假插件只需要实现 plugin-api 的接口（Plugin / CoreContext / Managed*），
 * 这些接口的 JVM 签名对 Java 完全可见（已用 javap 逐个核对过）。用 Java 的收益是
 * 可以用 JDK 自带的 javax.tools.JavaCompiler 在测试运行时编译：
 *   零新增依赖、零联网下载、不必改动 build.gradle.kts
 *   （后者与成员 loader 的写范围重叠，能不动就不动）。
 * 代价是假插件里用不上 Kotlin 语法糖——而它们本来就只有几十行。
 * 若改用 Kotlin，测试期需要拉起 Kotlin 编译前端（较慢，且很可能需要新依赖），
 * 换来的收益为零。这个取舍是刻意的。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 与父加载器的边界（决定了这套载体能不能用）
 * ────────────────────────────────────────────────────────────────────────────
 *  - `com.nmlite.plugin.*`（plugin-api）与 `FakeRecorder` 走【父加载器】解析。
 *    这正是 §6.3 要求的 parent-first：插件与宿主必须能互相看见这些类型。
 *  - 本类与各假插件类由【插件自己的 URLClassLoader】加载，
 *    故不同 jar 里的同名类互不相同——这是"每插件独立 ClassLoader"的观测基础。
 *
 * ⚠️ 若加载器用 `URLClassLoader(urls, null)`（parent = null）创建插件加载器，
 *    则 plugin-api 与 FakeRecorder 都解析不到，全部假插件会一次性失败。
 *    这不是假插件的缺陷，而是加载器偏离了 §6.3 的 parent-first 约定——
 *    报错会非常集中（所有插件同时 DISABLED），便于分辨。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.Capability;
import com.nmlite.plugin.CapabilityRequirement;
import com.nmlite.plugin.CoreContext;
import com.nmlite.plugin.Plugin;
import com.nmlite.plugin.PluginDescriptor;
import com.nmlite.plugin.loader.test.FakeRecorder;

import java.util.List;

public abstract class FakePluginBase implements Plugin {

    /**
     * 构建标记占位符，由 `JavaPluginPackager` 在编译前按 jar 替换。
     *
     * ⚠️ 存在的理由：reload 测试若只断言"Plugin 对象换了实例"，无法区分
     *    "确实加载了新 jar"与"旧 jar 被重新实例化了一遍"。
     *    构建标记让【代码内容本身】可观测：reload 后 buildTag 必须变成新的。
     */
    public static final String BUILD_TAG = "@FAKE_BUILD_TAG@";

    /** 观测通道用的稳定标识；对绝大多数假插件等于描述符 id。 */
    private final String traceId;

    /** 描述符 id。fake-broken-descriptor 刻意传空串以触发构造期校验失败。 */
    private final String descriptorId;

    private final String spiVersion;
    private final List<Capability> provides;
    private final List<CapabilityRequirement> requires;

    /** onLoad 注入。onStop 可能在 onStart 未成功时被调用，故声明为 volatile。 */
    private volatile CoreContext ctx;

    protected FakePluginBase(
            String traceId,
            String spiVersion,
            List<Capability> provides,
            List<CapabilityRequirement> requires) {
        this(traceId, traceId, spiVersion, provides, requires);
    }

    protected FakePluginBase(
            String traceId,
            String descriptorId,
            String spiVersion,
            List<Capability> provides,
            List<CapabilityRequirement> requires) {
        this.traceId = traceId;
        this.descriptorId = descriptorId;
        this.spiVersion = spiVersion;
        this.provides = provides;
        this.requires = requires;
        // 注册发生在【构造器】里：这样"类能加载、但描述符非法"的插件
        // 也会留下痕迹，测试能据此证明它确实被实例化过（而不是根本没被发现）。
        FakeRecorder.register(traceId, BUILD_TAG);
    }

    /**
     * ⚠️ 刻意【惰性】构造描述符，而不是在构造器里建好。
     *
     * 这让"描述符非法"与"类加载失败"成为两种【可区分】的失败：
     *   - fake-broken-descriptor：构造成功；调用本方法时抛 IllegalArgumentException
     *   - fake-broken-class      ：连构造都到不了，ServiceLoader 抛 ServiceConfigurationError
     * 若在构造器里建描述符，前者就会退化成后者，加载器给出的 reason 再也分不出该修哪里，
     * 于是"坏 jar 不拖垮核心"这条即使实现正确也测不到位。
     */
    @Override
    public PluginDescriptor getDescriptor() {
        return new PluginDescriptor(descriptorId, spiVersion, provides, requires);
    }

    @Override
    public void onLoad(CoreContext context) {
        this.ctx = context;
        record("onLoad");
        onLoaded(context);
    }

    @Override
    public void onStart() {
        record("onStart");
        onStarted();
    }

    /**
     * ⚠️ plugin-api 的 Plugin 文档要求：onStop 必须能在 onStart 未成功时被调用
     *    （半启动状态），任何在 onStart 里申请的东西都要能被 onStop 处理。
     *    本基类无条件记录并调用钩子，不做任何"是否启动过"的判断——
     *    正是为了让加载器能测到这条，否则一次失败的启动会留下无法回收的残留。
     */
    @Override
    public void onStop() {
        record("onStop");
        onStopped();
    }

    @Override
    public void onUnload() {
        record("onUnload");
        onUnloaded();
    }

    // ── 子类钩子（默认空实现：最小假插件无需覆写）────────────────────────────

    protected void onLoaded(CoreContext context) {
    }

    protected void onStarted() {
    }

    protected void onStopped() {
    }

    protected void onUnloaded() {
    }

    // ── 观测接口（供测试经反射调用；见 FAKE-PLUGINS.md 的"使用说明"）─────────

    /** 观测通道标识。 */
    public final String fakeTraceId() {
        return traceId;
    }

    /**
     * 本 jar 的构建标记。
     *
     * ⚠️ 存在的理由：reload 测试必须能区分"加载了新 jar"与"旧 jar 被重新实例化"。
     *    只改文件名不够——字节码相同时观测到的行为完全一样。
     *    构建标记让【代码内容】可辨识，于是"reload 后标记变了"成为可断言的事实。
     */
    public final String fakeBuildTag() {
        return BUILD_TAG;
    }

    /** 本插件经历过的生命周期事件序列（按发生顺序）。 */
    public final List<String> fakeEvents() {
        return FakeRecorder.eventsOf(traceId);
    }

    /** onLoad 注入的上下文；尚未装载时为 null。 */
    public final CoreContext fakeContext() {
        return ctx;
    }

    protected final void record(String event) {
        FakeRecorder.record(traceId, event);
    }

    /**
     * 写一个观测探针。
     *
     * ⚠️ 值一律是字符串。禁止把插件对象/Class/ClassLoader 存进探针——
     *    FakeRecorder 只在测试类路径上有一份，它持有的引用会让插件加载器
     *    永远无法回收，从而让"卸载后类可回收"的测试因【载体自己】而假红。
     */
    protected final void probe(String key, String value) {
        FakeRecorder.probe(traceId, key, value);
    }
}
