/*
 * OECM — P6 面板：**状态档名必须能解析**（不然会静默变灰）
 *
 * ============================================================================
 * 【这张网要防的是哪一次真实回归（2026-10-16，我搞坏的）】
 *
 *   面板里有**两套档名**：
 *     · 我们自己用的短名：`ok` / `warn` / `danger` / `info` / `neutral`
 *     · `STATUS_STYLE`（状态用的）沿用 **DSH 原语的档名**：
 *       `success` / `warning` / `danger` / `info` / `neutral`
 *
 *   把图例与逐项的状态标签从 DSH 的 `Tag` 换成我们自己的 `Pill` 时，
 *   **没检查这层映射** —— `success` / `warning` 不是 `PILL_PAIR` 的键，
 *   而 `Pill` 的兜底是 `PILL_PAIR.neutral` ⇒ **`PASS` 与 `DATA_MISSING` 双双变灰**。
 *   用户的反馈只有一句："通过怎么变成灰色的了" —— 一眼就看出来了，而测试全绿。
 *
 *   ⚠️ 更值得记的是：**上一轮的实测数据里就有它**（PASS 的描边与底色量出来都是灰的），
 *      写报告的人只看了 `border-width: 1px` 就宣布"修好了"。**量了却没读。**
 *
 *   ⇒ 所以本网钉的是**映射关系**：`STATUS_STYLE` 用到的每一个 tone，
 *     都必须在 `PILL_PAIR` 里能解析出**非 neutral** 的那一档。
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

/** 从 `STATUS_STYLE` 里抽出 `名字 → tone`（保留重复项，重复键由别的网管）。 */
function statusTones() {
  const begin = source.indexOf("const STATUS_STYLE = {");
  const end = source.indexOf("\n};", begin);
  assert.ok(begin >= 0 && end > begin, "找不到 STATUS_STYLE（被改名/搬走了？）");
  const block = source.slice(begin, end);
  const out = new Map();
  for (const m of block.matchAll(/([A-Z][A-Z_]+)\s*:\s*\{\s*tone:\s*"([a-z]+)"/gm)) {
    out.set(m[1], m[2]);
  }
  assert.ok(out.size > 0, "STATUS_STYLE 里一个 tone 都没抽到 —— 抽取器失效了，不能静默通过");
  return out;
}

/** `PILL_PAIR` 最终能解析出的档名（含 Object.assign 里的别名）。 */
function pillToneKeys() {
  const i = source.indexOf("const PILL_BASE = {");
  const j = source.indexOf("const PILL_PAIR = Object.assign(");
  assert.ok(i >= 0 && j > i, "找不到 PILL_BASE / PILL_PAIR 的定义");
  const base = new Set();
  for (const m of source.slice(i, j).matchAll(/([a-z]+):\s*\{/gm)) base.add(m[1]);
  const alias = new Map();
  const aliasBlock = source.slice(j, source.indexOf("\n});", j));
  for (const m of aliasBlock.matchAll(/([a-z]+):\s*PILL_BASE\.([a-z]+)/g)) alias.set(m[1], m[2]);
  assert.ok(base.size > 0, "PILL_BASE 一个键都没抽到 —— 抽取器失效");
  return { base, alias };
}

test("★★★ 每一个 STATUS_STYLE 的 tone 都必须在 PILL_PAIR 里能解析（不然它会静默变灰）", () => {
  const tones = statusTones();
  const { base, alias } = pillToneKeys();

  const unresolved = [];
  const resolvedToNeutral = [];
  for (const [status, tone] of tones) {
    if (base.has(tone)) {
      // 档名本身就是底色档 —— 只有本来就是 neutral 的状态才允许落在 neutral
      if (tone === "neutral" && status !== "SKIPPED_ROLE" && status !== "SKIPPED_IDLE_CROSS"
        && status !== "SKIPPED_UNUSED" && status !== "DISABLED") {
        resolvedToNeutral.push(status + "（tone=neutral）");
      }
      continue;
    }
    if (alias.has(tone)) {
      if (alias.get(tone) === "neutral") resolvedToNeutral.push(status + "（别名指向 neutral）");
      continue;
    }
    unresolved.push(status + " → tone=" + tone);
  }

  assert.deepEqual(
    unresolved,
    [],
    "★ 这些 tone 在 PILL_PAIR 里**解析不出来** ⇒ `Pill` 会静默退到 `neutral`（变灰）：\n  " +
      unresolved.join("\n  ") +
      "\n  这正是 2026-10-16 那次回归的形态（`success` / `warning` 没登记 ⇒ PASS 与 DATA_MISSING 变灰）。",
  );
  assert.deepEqual(
    resolvedToNeutral,
    [],
    "★ 这些状态的 tone 最终落在 neutral（灰）—— 除非它本来就是跳过族/关闭，否则是错的：\n  " +
      resolvedToNeutral.join("\n  "),
  );
});

test("★ 反向自证：抽出来的映射不是空的（抽取器失效时不能静默通过）", () => {
  const tones = statusTones();
  const { base } = pillToneKeys();
  assert.ok(tones.size >= 9, "STATUS_STYLE 抽到的条目太少（现在应当是 9 档）：" + String(tones.size));
  assert.ok(base.size >= 5, "PILL_BASE 抽到的档太少：" + String(base.size));
  // 两个最关键的对子必须真的存在（PASS 是绿的、FAIL 是红的）
  assert.equal(tones.get("PASS"), "success", "PASS 的 tone 应当是 success");
  assert.equal(tones.get("FAIL"), "danger", "FAIL 的 tone 应当是 danger");
  assert.ok(
    base.has("ok") && base.has("danger"),
    "PILL_BASE 里必须同时有 ok 与 danger 两档",
  );
});
