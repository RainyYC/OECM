/*
 * fake-incompatible-spi — 描述符合法，但 spiVersion 与核心不兼容。
 *
 * 用途：期望状态 = DISABLED（不是 BLOCKED），reason 必须指向 spiVersion。
 *
 * ⚠️ 与 fake-consumer-v2 的分工必须在数据上可分：两者的"不该启动"理由完全不同——
 *    BLOCKED 是"等条件具备后可能自愈"，DISABLED 是"需人工干预"。
 *    若加载器把两者混成一个状态，运维会分不清该等还是该修。
 *    本插件刻意【不声明任何 requires】，故它没有"依赖不满足"这个托词：
 *    若它被标成 BLOCKED，一定是加载器把状态用错了。
 *
 * ⚠️ spiVersion 写 2.0.0 是刻意的：兼容性按【主版本】判定（plugin-api 的
 *    PluginDescriptor 文档），故 2.0.0 必然不兼容当前核心的 1.x。
 */
package com.nmlite.plugin.fake;

import java.util.Collections;

public final class FakeIncompatibleSpiPlugin extends FakePluginBase {

    public FakeIncompatibleSpiPlugin() {
        super("fake-incompatible-spi", "2.0.0", Collections.emptyList(), Collections.emptyList());
    }
}
