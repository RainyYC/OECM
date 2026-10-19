/*
 * OECM — P6 面板：**「内部标识符只许在折叠里」**的网
 *
 * ============================================================================
 * 【这张网要防的是哪一次真实故障】
 *
 *   设备总览屏改版前，那一屏的**第一行**就是一条能力字符串：
 *       `本令牌能力（后端判定）：inspection.read · inspection.request ·
 *        inspection.trigger · approval.decide · device.read · device.manage ·
 *        device.credential.write · device.request（来源 human · operator）`
 *   紧接着是 `后端给的计数：count=1` —— 把 JSON 字段名直接端给运维。
 *   （设备视图里还有 `id=MOCK1 · trust=CONFIRMED · credential=PRESENT`、
 *     `code = NO_REPORT`、下拉框选项 `device.credential.write`。）
 *
 *   用户看过一屏之后给的判断是"网页设计太烂了"，而真正的问题是**信息层级**：
 *   这些是**排障**才看的东西（内部 wire 名、原始枚举值、JSON 字段名、路由），
 *   却占了首屏最贵的位置。改版后的规矩是：
 *
 *     ★ **内部标识符一个都不许出现在正文里，但一个都不许删** ——
 *       全部收进「技术细节（后端原始字段）」这个 `<details>` 折叠块，
 *       排障时点一下就能看到，随时能与后端原值对上。
 *
 * ============================================================================
 * 【★ 为什么本网钉的是**引用**而不是字面量（这一步想错就白写）】
 *
 *   最容易写出来的版本是"扫源码，看 `inspection.read` / `count=` 这些字面量
 *   是不是只出现在折叠块里"。**那个版本抓不到当初那个 bug**：
 *
 *     · 能力清单的字面量在文件顶部的 `CAP` 常量里（本来就该在那儿）；
 *       **渲染出去的那串**是变量 `capsText`；
 *     · `count=` 的字面量在 `rawStates` 的**声明**里（折叠块之前）；
 *       渲染用它拼的是变量。
 *
 *   ⇒ 也就是说：把 `capsText` 挪回页头渲染，**字面量一个都没动** —— 字面量式的网
 *     全绿，用户看到的却是顶上那一大条。**网必须钉住"这些值只被折叠块消费"**，
 *     所以本网按**引用**判：每个收起的值都
 *       ① 在本文件里出现恰好两次（一次声明、一次使用 —— 多一次就说明有人又在别处渲染了它）；
 *       ② 那一次使用**必须落在折叠块的源码区间内**；
 *       ③ 折叠块区间里**至少有一条**这样的引用（否则区间抽错了 ⇒ 大声失败，而不是静默通过）。
 *
 * ============================================================================
 * 【⚠️ 区间怎么划：源码顺序与渲染顺序**不是一回事**】
 *
 *   `techBody`（折叠块的内容）在源码里定义在**主渲染之前** ——
 *   所以"在折叠块之前出现的引用就是正文里的"这种按行号推断是**错的**。
 *   本网用两个锚点把区间**夹**出来，而不是猜顺序：
 *     · 起点：`const techBody = jsxs("div", {`
 *     · 终点：`const techFold = jsxs("details", {`
 *   两个锚点任一找不到 ⇒ 直接失败（改版把折叠块改名/搬走时必须有人来看一眼）。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const SRC = join(here, "..", "src", "client.js");
const source = readFileSync(SRC, "utf8");

/** 折叠块内容区间的两个锚点（找不到就大声失败，绝不静默通过）。 */
const FOLD_BEGIN = 'const techBody = jsxs("div", {';
const FOLD_END = 'const techFold = jsxs("details", {';

/**
 * 这些值**只许被折叠块消费**。
 *
 * 每个都满足"声明一次 + 使用一次（在折叠块里）"，所以出现次数是 2。
 * ⚠️ 加新项前先确认它在源码里确实是"声明一次、使用一次"——
 *    若某个值本来就要在主表里显示，那它**不属于**这张表（别硬塞进来把网弄成假的）。
 */
const FOLDED_ONLY = [
  // 能力清单（那一大条 `inspection.read · …`）——当初就摆在首屏第一行
  "capsText",
  // `trust=CONFIRMED · credential=PRESENT` 这类原始枚举值
  "rawStates",
  // ★ 本版把「报告来源」那一句从清单页移走了：清单页现在**只列设备**（不再取报告 ——
  //   报告属于设备页的结论摘要与「巡检」页签），所以 `reportSource` 这个值在源码里
  //   连同它的声明一起消失，不是"被挪到正文里"。为了不减少这张网的条目数，换成
  //   同一块折叠里新增的「创建者与创建时间」原值：它同样是"排障才看、正文不许占位"的值。
  //   创建者/创建时间（原样）
  "createdRaw",
  // 除已知字段外的其余字段（原样列出，不猜含义）
  "extras",
  // 指纹原值
  "fingerprints",
];

/** 计数：一个标识符在文本里出现几次（按整词，避免 `capsText` 命中 `capsTextX`）。 */
function countOf(text, name) {
  return (text.match(new RegExp("\\b" + name + "\\b", "g")) ?? []).length;
}

test("★★★ 面板：内部标识符只许在「技术细节」折叠块里被消费（当初它们占了首屏第一行）", () => {
  const begin = source.indexOf(FOLD_BEGIN);
  const end = source.indexOf(FOLD_END);
  assert.ok(
    begin >= 0,
    "找不到折叠块内容的起点锚点（" + FOLD_BEGIN + "）—— 折叠块被改名或搬走了？" +
      "本网靠这两个锚点夹出区间，锚点没了就必须有人来看一眼，不能静默跳过。",
  );
  assert.ok(
    end > begin,
    "找不到折叠块的终点锚点（" + FOLD_END + "），或它跑到起点前面去了。",
  );

  const outside = source.slice(0, begin) + source.slice(end);
  const inside = source.slice(begin, end);

  assert.ok(
    inside.length > 0,
    "夹出来的折叠块区间是空的 —— 区间划错了，本网会变成永远通过的空网。",
  );

  const problems = [];
  let foldedRefs = 0;

  for (const name of FOLDED_ONLY) {
    const total = countOf(source, name);
    const inFold = countOf(inside, name);
    const outFold = countOf(outside, name);

    // ③ 折叠块里必须真的有它 —— 否则是"区间抽错/这个名字被删了"，不是"没问题"
    assert.ok(
      inFold >= 1,
      name + " 在折叠块区间里一次都没出现 —— 要么区间划错了，要么它被删了。" +
        "内部标识符的规矩是「收起，不是删掉」。",
    );
    foldedRefs += inFold;

    // ①② 声明一次 + 只被折叠块使用
    if (outFold !== 1) {
      problems.push(
        name + " 在折叠块之外出现了 " + String(outFold) + " 次（应当只有那一次声明 = 1 次）" +
          "：多出来的那次就是有人又在正文里渲染了它 —— 那正是当初首屏第一行那条能力串的成因。",
      );
    }
    if (total !== inFold + outFold) {
      problems.push(name + " 的计数对不上（本网自己的 bug，请修本网）：total=" +
        String(total) + " in=" + String(inFold) + " out=" + String(outFold));
    }
  }

  assert.deepEqual(problems, [], problems.join("\n"));
  assert.ok(
    foldedRefs >= FOLDED_ONLY.length,
    "折叠块里至少应当有 " + String(FOLDED_ONLY.length) + " 条这样的引用，实际只有 " + String(foldedRefs),
  );
});

test("★ 反向自证：把一个收起的值挪到正文里，本网必须认出来", () => {
  // ⚠️ 这条不是重复上一条，而是**证明上一条有牙**：
  //    同一套判据跑在一份"被改坏"的源码上，必须报出问题。
  //    少了这一步，「网全绿」与「网根本没在看」长得一模一样。
  const begin = source.indexOf(FOLD_BEGIN);
  const end = source.indexOf(FOLD_END);
  assert.ok(begin > 0 && end > begin, "锚点找不到，自证无法进行（先修锚点）");

  /** 与上一条用例**同一套**判据：某个名字在折叠块之外出现几次。 */
  const outsideCount = (text, name) => {
    const b = text.indexOf(FOLD_BEGIN);
    const e = text.indexOf(FOLD_END);
    assert.ok(b > 0 && e > b, "干跑时锚点丢了");
    return countOf(text.slice(0, b) + text.slice(e), name);
  };

  // ① 真源码：只有一个"声明"落在折叠块之外
  assert.equal(
    outsideCount(source, "capsText"),
    1,
    "真源码里 capsText 在折叠块之外已经不止声明那一次了 —— 先修代码，再看本网。",
  );

  // ② 造一份坏源码：在**主渲染**里多插一次引用（模拟"又有人把它渲染到正文里"）。
  //    ⚠️ 插入点必须在折叠块区间**之外** —— 我第一次插在 `end` 那个位置，
  //       而 `end` 是终点锚点的起点 ⇒ 插进去的文本落在了区间**里面**，
  //       干跑于是"没造出坏情形"。位置挑错的自证，等于没自证。
  //    ⚠️ 锚点字符串在本文件里**不止一处**（设备视图那一屏的根也是 panel-root，
  //       而它在源码里更靠前）⇒ 必须从折叠块之后开始找，否则会插到别的屏上去
  //       （我第一次就是这么写的，自证于是报了"插入点应当在区间之后"）。
  const anchor = '"data-oecm-spike": "panel-root"';
  const at = source.indexOf(anchor, end);
  assert.ok(at > end, "插入点应当在折叠块区间之后（主渲染里）");
  const broken = source.slice(0, at) + "void capsText;\n      " + source.slice(at);
  assert.equal(
    outsideCount(broken, "capsText"),
    2,
    "干跑没造出「多一次引用」 —— 这条自证本身失效了，请修它（否则上一条用例可能是空网）。",
  );
});
