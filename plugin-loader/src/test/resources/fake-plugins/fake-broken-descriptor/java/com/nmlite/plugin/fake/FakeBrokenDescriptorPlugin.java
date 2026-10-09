/*
 * fake-broken-descriptor — 类完好，但描述符非法（id 为空串）。
 *
 * 用途：期望状态 = DISABLED，且【不得拖垮核心】——同目录下其它插件必须照常装载。
 *
 * ⚠️ "坏"必须是真实的：空 id 会被 PluginDescriptor 的 init 校验拒绝
 *    （require(id.isNotBlank())），而不是靠本插件的名字叫"broken"。
 *    自我检测试会显式断言【调用 getDescriptor() 确实抛出】，以此证明
 *    "坏"来自契约校验而非我们的假设。若哪天 plugin-api 放宽了这条校验，
 *    该自检会立刻变红，提示这个插件已经不再"坏"了——
 *    否则加载器那边的 DISABLED 断言会开始以"实得 LOADED"的形式失败，
 *    排查方向会指向加载器（错误的方向）。
 *
 * ⚠️ 描述符的构造是【惰性】的（见 FakePluginBase.getDescriptor()），
 *    所以本插件能成功实例化，失败发生在加载器读取描述符时。
 *    与 fake-broken-class（连实例化都到不了）形成两种可区分的坏法。
 */
package com.nmlite.plugin.fake;

import java.util.Collections;

public final class FakeBrokenDescriptorPlugin extends FakePluginBase {

    public FakeBrokenDescriptorPlugin() {
        // traceId 用插件名（观测通道需要它），descriptorId 传空串（触发校验失败）。
        super("fake-broken-descriptor", "", "1.0.0", Collections.emptyList(), Collections.emptyList());
    }
}
