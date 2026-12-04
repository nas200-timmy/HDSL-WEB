import test from "node:test";
import assert from "node:assert/strict";
import { markdownToPlainText } from "../src/studio/copyText.ts";

function strip(input: string): string {
  return markdownToPlainText(input);
}

test("标题、强调、行内代码只留文字", () => {
  assert.equal(strip("# 标题\n\n正文 **加粗** 和 *斜体* 与 `代码`。"),
    "标题\n\n正文 加粗 和 斜体 与 代码。");
});

test("列表去行首记号，保留缩进", () => {
  assert.equal(strip("- 第一项\n- 第二项\n  - 子项"), "第一项\n第二项\n  子项");
  assert.equal(strip("1. 第一\n2. 第二"), "第一\n第二");
});

test("任务列表去掉勾选框", () => {
  assert.equal(strip("- [ ] 待办\n- [x] 已完成"), "待办\n已完成");
});

test("引用去掉 > 记号", () => {
  assert.equal(strip("> 引用的一行"), "引用的一行");
});

test("代码块留内容、去围栏与语言标记", () => {
  assert.equal(strip("```java\nint a = 1;\n```"), "int a = 1;");
});

test("链接留文字，图片留 alt", () => {
  assert.equal(strip("[链接文字](https://example.com)"), "链接文字");
  assert.equal(strip("![alt](img.png)"), "alt");
  assert.equal(strip("[引用式][1]\n\n[1]: https://example.com"), "引用式");
});

test("表格转成制表符分隔，分隔行整行删除", () => {
  assert.equal(strip("| 名称 | 值 |\n|---|---|\n| a | 1 |"), "名称\t值\na\t1");
});

test("分隔线整行删除", () => {
  assert.equal(strip("---"), "");
});

test("删除线只留文字", () => {
  assert.equal(strip("~~删掉~~ 保留"), "删掉 保留");
});

test("转义的记号不被当成强调剥掉", () => {
  assert.equal(strip("\\*不是斜体\\*"), "*不是斜体*");
  assert.equal(strip("\\_不是斜体\\_"), "_不是斜体_");
});

test("多余空行收敛，首尾空白去掉", () => {
  assert.equal(strip("\n\n正文\n\n\n\n结尾\n\n"), "正文\n\n结尾");
});
