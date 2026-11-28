import { reactive } from "vue";
import { api, ApiError } from "../api/client";
import { encryptPassword } from "../api/crypto";
import type { WhoAmI } from "../api/types";

// Session state. The session itself is the HttpOnly cookie; this store only
// tracks what the panel told us about it.

export const auth = reactive({
  ready: false, // first /auth/status probe finished
  setupRequired: false,
  username: null as string | null,
  loginError: null as string | null,
  busy: false,
});

export async function probeAuth(): Promise<void> {
  try {
    const status = await api.get<{ setupRequired: boolean }>("/auth/status");
    auth.setupRequired = status.setupRequired;
  } catch {
    // Even a failed probe must not wedge the app on the loading screen.
    auth.setupRequired = false;
  }
  try {
    const who = await api.get<WhoAmI>("/auth/whoami");
    auth.username = who.username;
  } catch {
    auth.username = null;
  }
  auth.ready = true;
}

// The server key rotates on every panel start; a 400 naming a rotated key
// means our envelope used a stale descriptor, so we rebuild it once.
export async function login(username: string, password: string): Promise<boolean> {
  auth.busy = true;
  auth.loginError = null;
  try {
    let envelope = await encryptPassword(password);
    try {
      await api.post("/auth/login", { username, password: envelope });
    } catch (error) {
      if (error instanceof ApiError && error.status === 400 && /rotated/.test(error.message)) {
        envelope = await encryptPassword(password);
        await api.post("/auth/login", { username, password: envelope });
      } else {
        throw error;
      }
    }
    auth.username = username;
    return true;
  } catch (error) {
    auth.loginError = error instanceof Error ? error.message : String(error);
    return false;
  } finally {
    auth.busy = false;
  }
}

export async function setup(username: string, password: string): Promise<boolean> {
  auth.busy = true;
  auth.loginError = null;
  try {
    const envelope = await encryptPassword(password);
    await api.post("/auth/setup", { username, password: envelope });
    auth.username = username;
    auth.setupRequired = false;
    return true;
  } catch (error) {
    auth.loginError = error instanceof Error ? error.message : String(error);
    return false;
  } finally {
    auth.busy = false;
  }
}

export async function logout(): Promise<void> {
  try {
    await api.post("/auth/logout");
  } finally {
    auth.username = null;
  }
}
