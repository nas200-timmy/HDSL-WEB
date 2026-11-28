<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { ApiError, api } from "../api/client";
import { encryptPassword } from "../api/crypto";
import { auth } from "../store/auth";
import { system, refreshHealth } from "../store/system";
import { developer, refreshDeveloperStatus, revokeElevation } from "../store/terminal";

// System page: panel coordinates, Node runtimes, account (username/password
// change), and developer-mode status. Certificates / ACME stay in the
// original panel's settings — this surface intentionally keeps to what a
// fresh operator needs day one.

interface NodeResponse {
  system?: string;
  requirement?: string;
  default?: string;
  managed?: { version: string; disabled?: boolean }[];
}

const node = ref<NodeResponse | null>(null);
const nodeError = ref<string | null>(null);

const pwd = reactive({ current: "", next: "", confirm: "", message: null as string | null, ok: false });
const usr = reactive({ next: "", message: null as string | null, ok: false });

onMounted(async () => {
  await Promise.all([refreshNode(), refreshDeveloperStatus(), refreshHealth()]);
});

async function refreshNode(): Promise<void> {
  try {
    node.value = await api.get<NodeResponse>("/node");
    nodeError.value = null;
  } catch (error) {
    nodeError.value = error instanceof ApiError ? error.message : String(error);
  }
}

async function changePassword(): Promise<void> {
  pwd.message = null;
  pwd.ok = false;
  if (pwd.next !== pwd.confirm) {
    pwd.message = "两次输入的新密码不一致";
    return;
  }
  try {
    const current = await encryptPassword(pwd.current);
    const next = await encryptPassword(pwd.next);
    await api.post("/auth/password", { currentPassword: current, password: next });
    pwd.ok = true;
    pwd.current = pwd.next = pwd.confirm = "";
  } catch (error) {
    pwd.message = error instanceof ApiError ? error.message : String(error);
  }
}

async function changeUsername(): Promise<void> {
  usr.message = null;
  usr.ok = false;
  try {
    await api.post("/auth/username", { username: usr.next });
    auth.username = usr.next;
    usr.ok = true;
    usr.next = "";
  } catch (error) {
    usr.message = error instanceof ApiError ? error.message : String(error);
  }
}

const devStatus = computed(() => developer.status);
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>系统</h1>
        <div class="sub">面板坐标 · Node 运行时 · 账户与开发者模式</div>
      </div>
    </div>

    <div class="grid cols-2">
      <div class="card">
        <div class="card-title">面板</div>
        <div class="inst-meta" style="flex-direction: column; gap: 6px">
          <span>版本：{{ system.health?.version ?? "—" }}</span>
          <span>实例标识：{{ system.health?.instance ?? "—" }}</span>
          <span>JDK：{{ system.health?.java ?? "—" }}</span>
          <span v-if="system.info?.dataDir">数据目录：{{ system.info.dataDir }}</span>
          <span v-if="system.info?.port">端口：{{ system.info.port }}</span>
        </div>
      </div>

      <div class="card">
        <div class="card-title">开发者模式</div>
        <div class="inst-meta" style="flex-direction: column; gap: 6px">
          <span>HTTPS：{{ devStatus ? (devStatus.https ? "是" : "否") : "未知" }}</span>
          <span>Web Shell：{{ devStatus ? (devStatus.webShellEnabled ? "开启" : "关闭") : "未知" }}</span>
          <span>提权：{{ devStatus?.elevated ? `生效中（至 ${devStatus.expiresAt ?? "?"}）` : "未提权" }}</span>
        </div>
        <div style="margin-top: 12px" v-if="devStatus?.elevated">
          <button class="btn danger" @click="revokeElevation">立即结束提权</button>
        </div>
      </div>

      <div class="card">
        <div class="card-title">Node 运行时</div>
        <div v-if="nodeError" class="form-error">{{ nodeError }}</div>
        <div v-else-if="node" class="inst-meta" style="flex-direction: column; gap: 6px">
          <span>系统：{{ node.system ?? "—" }}</span>
          <span>默认：{{ node.default ?? "—" }}</span>
          <span v-for="m in node.managed ?? []" :key="m.version">
            托管：{{ m.version }}{{ m.disabled ? "（已禁用）" : "" }}
          </span>
        </div>
        <div v-else class="empty" style="padding: 12px">读取中…</div>
      </div>

      <div class="card">
        <div class="card-title">账户</div>
        <form class="field" @submit.prevent="changeUsername">
          <label>修改用户名（当前：{{ auth.username }}）</label>
          <input v-model="usr.next" class="input" placeholder="新用户名" />
          <div style="display: flex; gap: 8px; align-items: center">
            <button class="btn" :disabled="!usr.next" type="submit">改名</button>
            <span v-if="usr.ok" style="color: var(--ok); font-size: 12px">已更新</span>
            <span v-if="usr.message" class="form-error">{{ usr.message }}</span>
          </div>
        </form>
        <form @submit.prevent="changePassword" style="margin-top: 14px">
          <div class="field"><label>当前密码</label><input v-model="pwd.current" class="input" type="password" /></div>
          <div class="field"><label>新密码</label><input v-model="pwd.next" class="input" type="password" /></div>
          <div class="field"><label>确认新密码</label><input v-model="pwd.confirm" class="input" type="password" /></div>
          <div style="display: flex; gap: 8px; align-items: center">
            <button class="btn primary" :disabled="!pwd.current || !pwd.next" type="submit">修改密码</button>
            <span v-if="pwd.ok" style="color: var(--ok); font-size: 12px">已更新，其他会话已吊销</span>
            <span v-if="pwd.message" class="form-error">{{ pwd.message }}</span>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>
