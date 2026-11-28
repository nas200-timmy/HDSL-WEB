<script setup lang="ts">
import { computed, reactive, ref } from "vue";
import { ApiError, api } from "../api/client";
import StateBadge from "./StateBadge.vue";
import { dshLogs, deleteDsh, launchDsh, stopDsh } from "../store/instances";
import { openTerminal } from "../store/terminal";
import type { DshInstance } from "../api/types";
import { BASE } from "../api/client";

// One dsh instance. Actions here are the direct REST verbs; install progress
// rides the card while the version is being fetched.

const props = defineProps<{ instance: DshInstance }>();

const busy = reactive({ launch: false, stop: false, remove: false, logs: false });
const logs = ref<string[] | null>(null);
const actionError = ref<string | null>(null);
const confirmingDelete = ref(false);

const progress = computed(() => props.instance.install ?? null);

async function run(action: keyof typeof busy, fn: () => Promise<unknown>): Promise<void> {
  busy[action] = true;
  actionError.value = null;
  try {
    await fn();
  } catch (error) {
    actionError.value = error instanceof ApiError ? error.message : String(error);
  } finally {
    busy[action] = false;
  }
}

const openUrl = computed(() => (props.instance.url ? BASE + props.instance.url : null));

function fmtUptime(sec: number): string {
  if (sec < 60) return `${sec}s`;
  if (sec < 3600) return `${Math.floor(sec / 60)}m`;
  if (sec < 86400) return `${Math.floor(sec / 3600)}h${Math.floor((sec % 3600) / 60)}m`;
  return `${Math.floor(sec / 86400)}d`;
}

async function toggleLogs(): Promise<void> {
  if (logs.value !== null) {
    logs.value = null;
    return;
  }
  busy.logs = true;
  try {
    logs.value = await dshLogs(props.instance.id);
  } catch (error) {
    actionError.value = error instanceof Error ? error.message : String(error);
  } finally {
    busy.logs = false;
  }
}
</script>

<template>
  <div class="card inst-card">
    <div class="inst-head">
      <div>
        <div class="inst-name">{{ instance.name }}</div>
        <div class="inst-meta">
          <span>dsh {{ instance.version }}</span>
          <span v-if="instance.port">端口 {{ instance.port }}</span>
          <span v-if="instance.account">账户 {{ instance.account }}</span>
          <span v-if="instance.node">node {{ instance.node.version }}</span>
        </div>
      </div>
      <StateBadge :state="instance.state" />
    </div>

    <div v-if="progress && progress.state === 'installing'" class="progress" :class="{ indeterminate: progress.fraction < 0 }">
      <i :style="{ width: Math.max(0, progress.fraction * 100) + '%' }" />
    </div>
    <div v-else-if="instance.error" class="form-error">{{ instance.error }}</div>

    <div v-if="actionError" class="form-error">{{ actionError }}</div>

    <div class="inst-actions">
      <button
        v-if="instance.state !== 'running' && instance.state !== 'starting'"
        class="btn primary"
        :disabled="busy.launch"
        @click="run('launch', () => launchDsh(instance.id))"
      >{{ instance.state === "not_installed" ? "安装并启动" : "启动" }}</button>
      <button
        v-if="instance.state === 'running' || instance.state === 'starting'"
        class="btn"
        :disabled="busy.stop"
        @click="run('stop', () => stopDsh(instance.id))"
      >停止</button>
      <a v-if="openUrl && instance.state === 'running'" class="btn" :href="openUrl" target="_blank" rel="noopener">打开</a>
      <button
        v-if="instance.state === 'running'"
        class="btn"
        @click="openTerminal({ kind: 'dsh', id: instance.id, label: instance.name })"
      >终端</button>
      <button class="btn" :disabled="busy.logs" @click="toggleLogs">日志</button>
      <span v-if="instance.uptimeSec && instance.state === 'running'" class="uptime">uptime {{ fmtUptime(instance.uptimeSec) }}</span>
      <button
        v-if="!confirmingDelete && instance.state !== 'running'"
        class="btn danger"
        style="margin-left: auto"
        @click="confirmingDelete = true"
      >删除</button>
      <template v-if="confirmingDelete">
        <button class="btn danger" :disabled="busy.remove" @click="run('remove', () => deleteDsh(instance.id))">
          确认删除
        </button>
        <button class="btn" @click="confirmingDelete = false">取消</button>
      </template>
    </div>

    <div v-if="logs !== null" class="log-box">{{ logs.join("\n") || "（暂无日志）" }}</div>
  </div>
</template>
