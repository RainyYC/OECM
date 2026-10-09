/*
 * fake-broken-class — 类加载/链接失败（引用了不存在的类）。
 *
 * 用途：期望状态 = DISABLED，且【不得拖垮核心】——同目录其它插件照常装载。
 *
 * ⚠️⚠️ "坏"必须是【真实】的，这是本文件唯一需要解释的事。
 *
 *   本类引用 `com.nmlite.plugin.fake.absent.NowhereToBeFound`，它【不存在于任何地方】：
 *     - 不在 plugin-api 里
 *     - 不在测试类路径上
 *     - 【刻意】不放进 `_shared/java-stub/`：那是给 fake-broken-linkage 用的桩目录。
 *       两个坏插件必须引用【不同的】类名，否则"编译失败"与"链接失败"就会退化成同一种。
 *
 *   于是：
 *     - 用标准 classpath 编译本文件 → javac 直接报 "找不到符号"（编译失败）
 *     - 若有人手工把一个类文件塞进 jar → 加载期抛 NoClassDefFoundError
 *
 *   因此打包器【刻意不编译本插件】，改为产出两个产物：
 *     (1) 一个"发现得了、实例化必失败"的 jar：只含 META-INF/services 声明，
 *         不含任何 .class —— ServiceLoader 迭代到它时抛
 *         ServiceConfigurationError(TypeNotPresentException/ClassNotFoundException)
 *     (2) 一份 javac 的失败诊断，供自检断言"编译确实失败"
 *
 *   为什么不让它编译通过？因为"类加载失败"若能被编译通过，就说明引用是存在的，
 *   那这个插件测的就不是类加载失败，而是别的东西——名字与事实不符的载体
 *   会让加载器的容错测试给出虚假的绿。
 *
 * ⚠️ 若将来有人"顺手修好"了此文件（补上 AbsentHelper），自检会立刻报红：
 *    "fake-broken-class 居然编译成功了" —— 这比让加载器测试莫名其妙地失败要好查得多。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CoreContext;
import com.nmlite.plugin.fake.absent.NowhereToBeFound;

public final class FakeBrokenClassPlugin extends FakePluginBase {

    public FakeBrokenClassPlugin() {
        super("fake-broken-class", "1.0.0", java.util.Collections.emptyList(), java.util.Collections.emptyList());
    }

    @Override
    protected void onLoaded(CoreContext context) {
        // 这一行让 javac 必须解析 NowhereToBeFound：
        // 类不存在 → 编译失败 → 该插件永远拿不到 .class → 加载期必然失败。
        NowhereToBeFound.bootstrap();
    }
}
