<script setup lang="ts">
import { computed, reactive, ref } from "vue";
import DshInstanceCard from "../components/DshInstanceCard.vue";
import { createDsh, instances, refreshVersions } from "../store/instances";
import { ApiError } from "../api/client";
import { onMounted } from "vue";

// dsh instances: the desktop launcher's core surface. Create needs a version
// from the npm release list; auto-install is on by default (the server
// refuses create+install without a working Node preflight).

const showCreate = ref(false);
const form = reactive({ name: "", version: "", homeMode: "isolated" });
const creating = ref(false);
const createError = ref<string | null>(null);
const createNote = ref<string | null>(null);

onMounted(() => {
  if (instances.versions.length === 0) void refreshVersions();
});

const sorted = computed(() => [...instances.dsh].sort((a, b) => a.name.localeCompare(b.name)));

async function submit(): Promise<void> {
  creating.value = true;
  createError.value = null;
  createNote.value = null;
  try {
    const result = await createDsh({
      name: form.name,
      version: form.version,
      homeMode: form.homeMode,
    });
    createNote.value = result.installTaskId
      ? `实例已创建，安装任务 ${result.installTaskId} 进行中。`
      : "实例已创建。";
    form.name = "";
    showCreate.value = false;
  } catch (error) {
    createError.value = error instanceof ApiError ? error.message : String(error);
  } finally {
    creating.value = false;
  }
}
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>dsh 实例</h1>
        <div class="sub">{{ instances.dsh.length }} 个实例 · 独立 home 与端口 · 网页与终端双入口</div>
      </div>
      <button class="btn primary" @click="showCreate = true">新建实例</button>
    </div>

    <div v-if="createNote" class="task-row"><span class="task-msg">{{ createNote }}</span></div>

    <div v-if="sorted.length === 0" class="empty">还没有 dsh 实例。点右上角「新建实例」创建第一个。</div>
    <div v-else class="grid cols-2">
      <DshInstanceCard v-for="i in sorted" :key="i.id" :instance="i" />
    </div>

    <div v-if="showCreate" class="modal-backdrop" @click.self="showCreate = false">
      <form class="modal" @submit.prevent="submit">
        <h3>新建 dsh 实例</h3>
        <div class="field">
          <label>名称</label>
          <input v-model="form.name" class="input" placeholder="my-agent" />
        </div>
        <div class="field">
          <label>版本</label>
          <select v-if="instances.versions.length > 0" v-model="form.version" class="input">
            <option value="" disabled>选择版本…</option>
            <option v-for="v in instances.versions" :key="v.version" :value="v.version">
              {{ v.version }}
            </option>
          </select>
          <input v-else v-model="form.version" class="input" placeholder="0.6.96" />
        </div>
        <div class="field">
          <label>home 模式</label>
          <select v-model="form.homeMode" class="input">
            <option value="isolated">isolated — 实例独立 home（默认）</option>
            <option value="global">global — 全局共享</option>
            <option value="version_shared">version_shared — 同版本共享</option>
          </select>
        </div>
        <div class="form-error">{{ createError }}</div>
        <div class="modal-actions">
          <button class="btn" type="button" @click="showCreate = false">取消</button>
          <button class="btn primary" type="submit" :disabled="creating || !form.name || !form.version">
            创建
          </button>
        </div>
      </form>
    </div>
  </div>
</template>
