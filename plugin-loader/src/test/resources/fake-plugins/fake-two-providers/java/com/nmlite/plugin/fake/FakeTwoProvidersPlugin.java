/*
 * fake-two-providers — 与 fake-provider 提供【同名同版本】能力 → 注册表必须拒绝歧义。
 *
 * 用途：验证"同名能力被两个插件提供 → 报错，不可静默覆盖"。
 *
 * ⚠️⚠️ 这条测试【不能】断言"后来者被拒"或"先来者被拒"。
 *
 *   两个 jar 的加载顺序由 WatchService 事件顺序与目录遍历顺序决定，
 *   那是【文件系统】层面的事实，不是契约。断言某个特定的赢家，
 *   等于把测试钉在一个未定义的行为上：它在开发机上绿、在 CI 上红，
 *   而且红了以后最容易被"顺手改成看运气"的方式修掉。
 *
 *   契约只保证两件事，测试也应只断言这两件：
 *     ① 恰好有一个提供方胜出（注册表里这个能力不是空的）
 *     ② 另一个被明确标记（DISABLED/BLOCKED + reason 说明重复提供），
 *        且【核心没倒】——其余插件照常工作
 *   谁胜出由加载器的确定性策略决定（例如按 id 字典序），
 *   若加载器真选了固定策略，测试再补一条"策略确实确定"的断言也不迟。
 *
 * ⚠️ 能力名与版本从 CrossService 常量取（同 fake-provider），
 *    这样"同名同版本"不依赖我在两处手抄同一个字符串。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.Capability;
import com.nmlite.plugin.CrossService;

import java.util.Collections;

public final class FakeTwoProvidersPlugin extends FakePluginBase {

    public FakeTwoProvidersPlugin() {
        super(
                "fake-two-providers",
                "1.0.0",
                Collections.singletonList(new Capability(
                        CrossService.CAPABILITY_NAME, CrossService.CAPABILITY_VERSION)),
                Collections.emptyList());
    }
}
