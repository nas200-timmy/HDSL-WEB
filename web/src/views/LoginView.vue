<script setup lang="ts">
import { reactive, ref } from "vue";
import { useRouter } from "vue-router";
import { auth, login, setup } from "../store/auth";
import { startEvents } from "../store/events";
import { refreshAll, refreshVersions } from "../store/instances";
import { refreshHealth, refreshSystem } from "../store/system";

const router = useRouter();
const form = reactive({ username: "", password: "", confirm: "" });
const busy = ref(false);

// First run: the status probe said no user exists, so this same card doubles
// as the setup form.
const isSetup = () => auth.setupRequired;

async function submit(): Promise<void> {
  busy.value = true;
  const ok = isSetup()
    ? await setup(form.username, form.password)
    : await login(form.username, form.password);
  busy.value = false;
  if (!ok) return;
  // The event socket and first data pull only make sense with a session.
  startEvents();
  await Promise.all([refreshAll(), refreshVersions(), refreshHealth(), refreshSystem()]);
  await router.push({ name: "overview" });
}
</script>

<template>
  <div class="login-page">
    <form class="login-card" @submit.prevent="submit">
      <div class="login-logo">H</div>
      <h1>{{ isSetup() ? "初始化面板" : "登录 HDSL" }}</h1>
      <p class="tagline">
        {{ isSetup() ? "创建第一个账户，它会成为唯一的初始管理员。" : "单容器 · 单端口 · 十一款 agent 一个面板" }}
      </p>
      <div class="field">
        <label>用户名</label>
        <input v-model="form.username" class="input" autocomplete="username" placeholder="admin" />
      </div>
      <div class="field">
        <label>密码</label>
        <input
          v-model="form.password"
          class="input"
          type="password"
          :autocomplete="isSetup() ? 'new-password' : 'current-password'"
          placeholder="••••••••"
        />
      </div>
      <div v-if="isSetup()" class="field">
        <label>确认密码</label>
        <input v-model="form.confirm" class="input" type="password" autocomplete="new-password" />
      </div>
      <div class="form-error">
        {{ isSetup() && form.confirm !== form.password ? "两次输入的密码不一致" : auth.loginError }}
      </div>
      <button
        class="btn primary"
        style="width: 100%; padding: 10px"
        :disabled="busy || !form.username || !form.password || (isSetup() && form.confirm !== form.password)"
        type="submit"
      >
        {{ busy ? "…" : isSetup() ? "创建并进入" : "登录" }}
      </button>
      <p style="color: var(--ink-faint); font-size: 11.5px; margin-top: 16px">
        密码以一次性加密信封提交（X25519 + HKDF + ChaCha20-Poly1305），HTTP 下也不落明文。
      </p>
    </form>
  </div>
</template>
