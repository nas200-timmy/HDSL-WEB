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

export interface VerifyResult {
  ok: boolean;
  models?: { id?: string; name?: string }[];
  error?: string;
  note?: string;
}

export const accountsApi = {
  list: () => api.get<{ accounts: Account[] }>("api/accounts"),

  create: async (body: CreateAccountBody) =>
    api.post<{ account: Account; verified?: boolean; verifyError?: string }>("api/accounts", {
      ...body,
      apiKey: await sealPassword(body.apiKey),
    }),

  verify: (name: string) => api.get<VerifyResult>(`api/accounts/${seg(name)}/verify`),

  update: async (name: string, body: { label?: string; model?: string; apiKey?: string; endpoint?: string }) => {
    const sealed = body.apiKey !== undefined ? { apiKey: await sealPassword(body.apiKey) } : {};
    return api.patch<{ account: Account }>(`api/accounts/${seg(name)}`, { ...body, ...sealed });
  },

  remove: (name: string) => api.del<{ ok: boolean }>(`api/accounts/${seg(name)}`),
};

export const vendorsApi = {
  list: () =>
    api.get<{
      vendors: {
        id: string;
        name: string;
        endpoint: string | null;
        envVar?: string;
        kinds?: string[];
        preferred?: boolean;
      }[];
    }>("api/vendors"),
};
