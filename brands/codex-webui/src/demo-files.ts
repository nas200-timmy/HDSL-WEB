import type { FileEntry, FileScope } from "./types";
import { officeFormat } from "../server/preview-limits";

const users = `import { Router } from "express";
import { z } from "zod";

export const users = Router();

const userSchema = z.object({
  name: z.string().trim().min(1),
  email: z.string().email(),
});

type User = z.infer<typeof userSchema>;
const records: User[] = [];

users.get("/", (_req, res) => {
  res.json(records);
});

users.post("/", (req, res) => {
  const result = userSchema.safeParse(req.body);
  if (!result.success) {
    return res.status(400).json({
      error: "Invalid input",
      issues: result.error.issues,
    });
  }

  records.push(result.data);
  return res.status(201).json(result.data);
});
`;
const project = [
  ["src/server/users.ts", users],
  [
    "src/server/index.ts",
    'import express from "express";\nimport { users } from "./users";\n\nconst app = express();\napp.use(express.json());\napp.use("/api/users", users);\nexport default app;\n',
  ],
  [
    "tests/users.test.ts",
    'import { test, expect } from "vitest";\nimport request from "supertest";\nimport app from "../src/server";\n\ntest("rejects missing email", async () => {\n  const response = await request(app).post("/api/users").send({ name: "Lin" });\n  expect(response.status).toBe(400);\n});\n',
  ],
  [
    "package.json",
    JSON.stringify(
      {
        name: "users-api",
        private: true,
        scripts: { test: "vitest run" },
        dependencies: { express: "^5.0.0", zod: "^4.0.0" },
        devDependencies: { supertest: "^7.1.0", vitest: "^3.2.0" },
      },
      null,
      2,
    ) + "\n",
  ],
  [
    "README.md",
    "# Users API\n\nCreate a user with `POST /api/users`. Include a name and a valid email address.\n\n## Try the editor\n\nPress **Ctrl / ⌘ K** and open `users.ts`. Saved demo changes last until you reload this page.\n",
  ],
] as const;

type Message = {
  type: string;
  scope: FileScope;
  path?: string;
  query?: string;
  directory?: string;
  name?: string;
  content?: string | Blob;
};
// One in-memory directory per project or session. The static preview never calls a file API.
const roots = new Map<string, Map<string, string | Blob | URL>>();
export function demoFiles(message: Message, owner: string) {
  const session = message.scope === "thread";
  const root = message.scope + ":" + owner;
  let files = roots.get(root);
  if (!files) {
    files = session
      ? new Map([
          [
            "session-notes.md",
            "# Session notes\n\nAttachments and standalone deliverables for this conversation appear here.\n",
          ],
        ])
      : new Map<string, string | Blob | URL>([
          ...project,
          ["Office/Brief.docx", new URL("./samples/Brief.docx", import.meta.url)],
          ["Office/Plan.xlsx", new URL("./samples/Plan.xlsx", import.meta.url)],
          ["Office/Review.pptx", new URL("./samples/Review.pptx", import.meta.url)],
        ]);
    roots.set(root, files);
  }
  let path = message.path || "";
  if (message.type === "fs.list") {
    const prefix = path ? path + "/" : "";
    const entries = new Map<string, FileEntry>();
    for (const key of files.keys()) {
      if (!key.startsWith(prefix)) continue;
      const rest = key.slice(prefix.length);
      const name = rest.split("/")[0];
      entries.set(name, {
        name,
        path: prefix + name,
        type: rest.includes("/") ? "directory" : "file",
      });
    }
    return { entries: Array.from(entries.values()) };
  }
  if (message.type === "fs.search") {
    const query = message.query?.trim().toLowerCase();
    const entries: FileEntry[] = [];
    for (const path of files.keys()) {
      if (query && path.toLowerCase().includes(query))
        entries.push({ path, name: path.split("/").pop()!, type: "file" });
    }
    return { entries, truncated: false };
  }
  if (message.type === "fs.create") {
    const name = message.name?.trim();
    if (!name || name === "." || name === ".." || /[\\/]/.test(name))
      return { error: "Invalid file name" };
    path = [message.directory, name].filter(Boolean).join("/");
    if (files.has(path) || Array.from(files.keys()).some((key) => key.startsWith(path + "/")))
      return { error: "File already exists" };
    files.set(path, message.content ?? "");
  }
  if (!files.has(path)) return { error: "File not found" };
  if (message.type === "fs.delete") {
    files.delete(path);
    return { file: { path } };
  }
  if (message.type === "fs.write") files.set(path, message.content ?? "");
  const content = files.get(path)!;
  if (officeFormat(path) && typeof content !== "string")
    return {
      file: {
        path,
        source: content instanceof URL ? content.href : content,
        size: content instanceof URL ? 0 : content.size,
        kind: "office",
        previewable: true,
      },
    };
  if (typeof content !== "string") return { error: "Unsupported demo file" };
  return {
    file: {
      path,
      content,
      size: new TextEncoder().encode(content).length,
      previewable: true,
      kind: "text",
      mime: "text/plain",
    },
  };
}
