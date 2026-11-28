<script setup lang="ts">
import { computed, reactive } from "vue";
import { ApiError, api } from "../api/client";
import { instances, refreshTasks } from "../store/instances";

// Task center: every known task newest-first, with cancel and approve where
// the server offers them.

const busy = reactive<Record<string, boolean>>({});
const actionError = computed(() => instances.lastError);

const sorted = computed(() => instances.tasks);

function fmtState(state: string): string {
  switch (state) {
    case "running":
      return "运行中";
    case "success":
      return "成功";
    case "failed":
      return "失败";
    case "cancelled":
      return "已取消";
    default:
      return state;
  }
}

async function cancel(id: string): Promise<void> {
  busy[id] = true;
  try {
    await api.post(`/tasks/${id}/cancel`);
    await refreshTasks();
  } catch (error) {
    instances.lastError = error instanceof ApiError ? error.message : String(error);
  } finally {
    busy[id] = false;
  }
}
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>任务</h1>
        <div class="sub">安装、下载与构建任务 · 每 15 秒与事件通道自动刷新</div>
      </div>
      <button class="btn" @click="refreshTasks">刷新</button>
    </div>

    <div v-if="actionError" class="form-error">{{ actionError }}</div>
    <div v-if="sorted.length === 0" class="empty">暂无任务记录。</div>
    <div v-for="task in sorted" :key="task.id" class="task-row">
      <span class="task-kind">{{ task.kind }}</span>
      <span class="task-msg">
        {{ task.message || task.id }}
        <span v-if="task.error" style="color: var(--bad)"> · {{ task.error }}</span>
      </span>
      <span class="progress" :class="{ indeterminate: task.state === 'running' && task.fraction < 0 }">
        <i :style="{ width: Math.max(0, Math.min(1, task.fraction) * 100) + '%' }" />
      </span>
      <span class="state-badge" :style="{ '--state-color': task.state === 'failed' ? 'var(--bad)' : undefined }">
        {{ fmtState(task.state) }}
      </span>
      <button v-if="task.state === 'running'" class="btn danger" :disabled="busy[task.id]" @click="cancel(task.id)">
        取消
      </button>
    </div>
  </div>
</template>
