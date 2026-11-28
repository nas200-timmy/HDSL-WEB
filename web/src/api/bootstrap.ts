// /api/bootstrap (BootstrapApiServlet) — the runtime-environment ledger:
// what the panel can provide, what is already here, what it would fetch.

import { api } from "../lib/http";

export const bootstrapApi = {
  page: () =>
    api.get<{ catalog: unknown; bundles: unknown[]; generatedAt?: string }>("api/bootstrap"),

  install: (bundle: string) =>
    api.post<{ taskId: string }>("api/bootstrap/install", { bundle }),
};
