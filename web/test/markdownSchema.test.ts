import assert from "node:assert/strict";
import { test } from "node:test";
import { prepareText } from "../src/pages/chat/markdown-schema.ts";

test("prepareText 给未闭合反引号围栏补闭合，已闭合不动", () => {
  assert.equal(prepareText("前文\n\n```ts\nconst a = 1;\n"), "前文\n\n```ts\nconst a = 1;\n```\n");
  const closed = "```ts\nconst a = 1;\n```\n后文";
  assert.equal(prepareText(closed), closed);
});

test("prepareText 支持波浪号围栏、1~3 空格缩进与围栏长度匹配", () => {
  assert.equal(prepareText("~~~python\nprint(1)\n"), "~~~python\nprint(1)\n~~~\n");
  assert.equal(prepareText("  ```bash\nls\n"), "  ```bash\nls\n```\n");

  const fourTicksWithInnerThree = "````md\n示例：\n```\n内部反引号\n";
  assert.equal(prepareText(fourTicksWithInnerThree), `${fourTicksWithInnerThree}\`\`\`\`\n`);

  const fourIndentedIsCodeNotFence = "段落\n\n    ```\n    缩进四格是代码内容\n";
  assert.equal(prepareText(fourIndentedIsCodeNotFence), fourIndentedIsCodeNotFence);
});

test("prepareText 不把 info 字符串含反引号的行当作围栏开启", () => {
  const text = "```` `` `x` `` 说明文字";
  assert.equal(prepareText(text), text);
});

test("prepareText 保留 citation 链接转换", () => {
  const out = prepareText("看这里 [citation:1]", { sources: [{ title: "a", url: "https://example.com/a" } as never] });
  assert.equal(out, "看这里 [1](https://example.com/a)");
});
