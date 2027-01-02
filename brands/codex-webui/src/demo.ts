import type { Thread, UiItem } from "./types";

const demoNow = Date.now();
export const demoThreads: Thread[] = [
  { id: "demo", preview: "完善错误处理", updatedAt: Date.now() / 1000 },
  { id: "cache", preview: "添加缓存层", updatedAt: Date.now() / 1000 - 86400 },
  { id: "auth", preview: "重构认证流程", updatedAt: Date.now() / 1000 - 172800 },
  { id: "tests", preview: "修复不稳定的测试", updatedAt: Date.now() / 1000 - 259200 },
];
export const demoItems: UiItem[] = [
  {
    type: "user_message",
    id: "u1",
    text: "为 /api/users 接口添加参数校验。",
    timestamp: demoNow - 85_000,
    turnId: "demo-turn-1",
    turnStartedAt: demoNow - 85_000,
    turnCompletedAt: demoNow - 16_000,
    turnDurationMs: 69_000,
  },
  {
    type: "assistant_message",
    id: "a1",
    text: "I’ll validate requests in [src/server/users.ts](/home/demo/project/src/server/users.ts) and return a `400` response when a field is invalid.\n\n```ts\nconst userSchema = z.object({\n  name: z.string().trim().min(1),\n  email: z.string().email(),\n});\n```",
    streaming: false,
    timestamp: demoNow - 78_000,
    turnId: "demo-turn-1",
  },
  {
    type: "thinking",
    id: "t1",
    text: "我先查看接口及其请求结构，再做一个小范围、针对性的修改。",
    status: "done",
    turnId: "demo-turn-1",
  },
  { type: "file_read", id: "r1", path: "src/server/users.ts", turnId: "demo-turn-1" },
  {
    type: "command",
    id: "c1",
    command: "npm test",
    output: "PASS  tests/users.test.ts\nTests: 8 passed, 8 total\nTime: 1.42s",
    status: "done",
    turnId: "demo-turn-1",
  },
  {
    type: "file_change",
    id: "f1",
    path: "src/server/users.ts",
    diff: "@@ -21,7 +21,12 @@ export async function createUser(req, res) {\n-  if (!email || !name) return res.status(400).json({ error: 'Missing fields' });\n+  const result = userSchema.safeParse(req.body);\n+  if (!result.success) {\n+    return res.status(400).json({\n+      error: 'Invalid input'\n+    });\n+  }",
    status: "completed",
    turnId: "demo-turn-1",
  },
  {
    type: "file_change",
    id: "f2",
    path: "package.json",
    diff: '@@ -12,6 +12,7 @@\n   "dependencies": {\n+    "zod": "^4.0.0",\n     "express": "^5.0.0"\n   }',
    status: "completed",
    turnId: "demo-turn-1",
  },
  {
    type: "approval",
    id: "p1",
    requestId: 99,
    description: "npm install zod",
    status: "pending",
    decisions: [
      "accept",
      { acceptWithExecpolicyAmendment: { execpolicy_amendment: ["npm", "install"] } },
      "acceptForSession",
      "decline",
    ],
    approvalKind: "command",
  },
];

const demoProgress: UiItem[] = [
  {
    type: "assistant_message",
    id: "update1",
    turnId: "demo-turn-1",
    phase: "commentary",
    streaming: false,
    text: "我先看一下用户接口如何处理非法请求，以及现有测试覆盖了哪些场景。",
  },
  demoItems[3],
  {
    type: "command",
    id: "search",
    turnId: "demo-turn-1",
    command: "rg /api/users tests",
    status: "done",
    output:
      'tests/users.test.ts:  const response = await request(app).post("/api/users").send({ name: "Lin" });',
  },
  {
    type: "assistant_message",
    id: "update2",
    turnId: "demo-turn-1",
    phase: "commentary",
    streaming: false,
    text: "接口目前只检查字段是否存在、未校验邮箱格式。我会补上字段校验，然后运行测试验证。",
  },
  demoItems[5],
  demoItems[6],
];
export const demoChatItems: UiItem[] = [
  demoItems[0],
  ...demoProgress,
  demoItems[4],
  {
    type: "assistant_message",
    id: "answer",
    turnId: "demo-turn-1",
    phase: "final_answer",
    streaming: false,
    timestamp: demoNow - 16_000,
    text: "Added validation to [src/server/users.ts](/home/demo/project/src/server/users.ts). The endpoint now returns `400` for blank names or invalid email addresses.\n\n```ts\nconst userSchema = z.object({\n  name: z.string().trim().min(1),\n  email: z.string().email(),\n});\n```\n\nAll 8 tests passed.",
  },
];

export const demoWorkingItems: UiItem[] = [
  {
    ...demoItems[0],
    turnStartedAt: demoNow - 16000,
    turnDurationMs: undefined,
    turnCompletedAt: undefined,
    timestamp: demoNow - 16000,
  },
  ...demoProgress,
  {
    type: "command",
    id: "running",
    turnId: "demo-turn-1",
    command: "npm test -- tests/users.test.ts",
    status: "running",
    output: "Running validation tests…\n✓ rejects a missing email\n✓ trims whitespace around names",
  },
];

export const demoQuestionItems: UiItem[] = [
  {
    type: "user_message",
    id: "question-user",
    text: "帮我规划一个交互式问答流程。",
    timestamp: demoNow - 20_000,
    turnId: "question-turn",
  },
  {
    type: "assistant_message",
    id: "question-intro",
    text: "我先了解一下现有工作流，有几个偏好需要确认后再开始实现。",
    streaming: false,
    timestamp: demoNow - 15_000,
    turnId: "question-turn",
  },
  {
    type: "question",
    id: "demo-question",
    source: "message",
    blocking: false,
    status: "pending",
    timestamp: demoNow - 10_000,
    turnId: "question-turn",
    questions: [
      {
        id: "scope",
        header: "Scope",
        question: "这个网页工作台需要支持哪些交互方式？",
        isOther: true,
        isSecret: false,
        options: [
          {
            label: "提问确认与计划确认（推荐）",
            description: "先回答执行中的提问，再审阅计划后执行。",
          },
          {
            label: "仅提问确认",
            description: "保持现有工作流程，并加入原生问答卡片。",
          },
        ],
      },
      {
        id: "experience",
        header: "Experience",
        question: "对交互或界面布局有什么偏好？",
        isOther: true,
        isSecret: false,
        options: null,
      },
    ],
  },
];
export const demoPlanItems: UiItem[] = [
  {
    type: "user_message",
    id: "plan-user",
    text: "为网页工作台规划一个交互式问答流程。",
    timestamp: demoNow - 20_000,
    turnId: "plan-turn",
  },
  {
    type: "plan",
    id: "demo-plan",
    text: "## Interactive questions and plan confirmation\n\n1. Connect native Codex questions to an answer card.\n2. Support choices, custom answers and multiple questions.\n3. Preserve drafts and restore pending questions after refresh.\n4. Show a proposed plan, then let the user implement or revise it.\n\nUse the existing connection and keep memory usage bounded.",
    streaming: false,
    ready: true,
    timestamp: demoNow - 5_000,
    turnId: "plan-turn",
  },
];
