/*
 * fake-provider — 提供 cross-management@1.0.0 的能力插件。
 *
 * 用途：① 依赖拓扑里的"被依赖者"；② 注册表正常写入路径；
 *       ③ 与 fake-two-providers 组成"同名同版本能力被两个插件提供"的歧义场景。
 *
 * ⚠️ 能力名与版本【刻意从 CrossService 的常量取】，不写字符串字面量。
 *    理由：测试若自己抄一遍 "cross-management"/1.0.0，那么当契约里的常量改名时，
 *    假插件会"自己和自己一致"地继续通过，而真实插件早已不满足——
 *    这正是要防的那类静默失效。取常量则改名会立刻编译失败。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.Capability;
import com.nmlite.plugin.CrossService;
import com.nmlite.plugin.CoreContext;
import com.nmlite.plugin.ManagedExecutor;

import java.util.Collections;

public final class FakeProviderPlugin extends FakePluginBase {

    public FakeProviderPlugin() {
        super(
                "fake-provider",
                "1.0.0",
                Collections.singletonList(new Capability(
                        CrossService.CAPABILITY_NAME, CrossService.CAPABILITY_VERSION)),
                Collections.emptyList());
    }

    @Override
    protected void onStarted() {
        // 申请一个受管 executor：被依赖的插件若在卸载时泄漏线程，
        // "卸载被依赖者必须 BLOCKED"的测试就可能在正确实现上假红（残留线程干扰后续断言）。
        // 故这里主动申请一个，让回收路径也被走到。
        ManagedExecutor exec = fakeContext().newExecutor("fake-provider-worker");
        probe("executorKind", exec.getResourceKind());
    }
}
