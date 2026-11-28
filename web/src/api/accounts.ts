// /api/accounts/* (AccountsApiServlet) — supplier keys. The API never
// returns an apiKey; entries carry `maskedKey`. Mutations broadcast
// {"type":"accounts-changed"} on the `accounts` WS topic.

import { api, seg } from "../lib/http";
import { sealPassword } from "../lib/crypto";
import type { Account } from "./types";

export interface CreateAccountBody {
  vendor?: string;
  endpoint?: string;
  apiKey: string;
  label?: string;
  model?: string;
  kind?: string;
  protocol?: string;
}

export const accountsApi = {
  list: () => api.get<{ accounts: Account[] } | Account[]>("api/accounts"),

  /// The key travels in the password envelope; the server answers
  /// `{ok, models}` or `{ok:false, error}` after asking the vendor live.
  create: async (body: CreateAccountBody) =>
    api.post<Account>("api/accounts", { ...body, apiKey: await sealPassword(body.apiKey) }),

  verify: (name: string) =>
    api.get<{ ok: boolean; models?: unknown[]; error?: string }>(
      `api/accounts/${seg(name)}/verify`),

  update: async (name: string, body: { label?: string; model?: string; apiKey?: string }) => {
    const sealed = body.apiKey !== undefined ? { apiKey: await sealPassword(body.apiKey) } : {};
    return api.patch<Account>(`api/accounts/${seg(name)}`, { ...body, ...sealed });
  },

  remove: (name: string) => api.del<{ ok: boolean }>(`api/accounts/${seg(name)}`),
};
