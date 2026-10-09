/*
 * 仅供 fake-broken-linkage 使用的【编译期桩】，刻意【不】打进任何 jar。
 *
 * 用途：制造一种与 fake-broken-class 不同的"坏"——
 *   - fake-broken-class  ：连编译都过不去（引用完全不存在的东西）
 *   - fake-broken-linkage：编译【成功】（因为本桩在编译期可见），
 *                          但运行时 jar 里没有它 → NoClassDefFoundError
 *
 * ⚠️ 为什么要造第二种？因为两者在加载器里触发的【时机】不同：
 *   前者的 ServiceLoader 在【发现/实例化】阶段就抛 ServiceConfigurationError，
 *   后者在【实例化】阶段抛 NoClassDefFoundError（Error，不是 Exception）。
 *   加载器若只 catch Exception，第二种会直接逃逸出去打断整轮扫描——
 *   那正是"坏 jar 拖垮核心"最现实的形态。只测第一种的话这个洞测不出来。
 *
 * ⚠️ 打包器必须把本目录从 jar 中排除。若被误打进去，本插件会变成好插件，
 *    自检里的"实例化必须失败"断言会变红——这是刻意的相互约束。
 */
package com.nmlite.plugin.fake.missing;

public final class AbsentHelper {

    private AbsentHelper() {
    }

    public static void bootstrap() {
        // 空实现：本桩只在编译期存在，运行期不可达。
    }
}
