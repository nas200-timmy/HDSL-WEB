<script setup lang="ts">
import { computed, reactive, ref } from "vue";
import { ApiError, api, BASE } from "../api/client";
import StateBadge from "./StateBadge.vue";
import { launchBrand, stopBrand, deleteBrand, refreshInstances, type BrandMeta } from "../store/instances";
import { openTerminal } from "../store/terminal";
import type { BrandInstance } from "../api/types";

const props = defineProps<{
  brand: BrandMeta;
  instance: BrandInstance;
  family?: "brand" | "zcode";
}>();

const busy = reactive({ launch: false, stop: false, remove: false });
const actionError = ref<string | null>(null);
const confirmingDelete = ref(false);

const family = computed(() => props.family ?? "brand");

const openUrl = computed(() => (props.instance.url ? BASE + props.instance.url : null));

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

function launch(): Promise<void> {
  // zcode and brand instances share the same verb shape but different routes;
  // the store keeps both behind launchBrand/stopBrand for brands and the
  // zcode servlet answers the same path pattern.
  if (family.value === "zcode") {
    return runZcode("launch");
  }
  return run("launch", () => launchBrand(props.brand.id, props.instance.id));
}

function stop(): Promise<void> {
  if (family.value === "zcode") {
    return runZcode("stop");
  }
  return run("stop", () => stopBrand(props.brand.id, props.instance.id));
}

function remove(): Promise<void> {
  if (family.value === "zcode") {
    return runZcode("remove");
  }
  return run("remove", () => deleteBrand(props.brand.id, props.instance.id));
}

async function runZcode(verb: "launch" | "stop" | "remove"): Promise<void> {
  const key = verb === "remove" ? "remove" : verb;
  busy[key] = true;
  actionError.value = null;
  try {
    if (verb === "remove") {
      await api.delete(`/zcode/instances/${props.instance.id}`);
    } else {
      await api.post(`/zcode/instances/${props.instance.id}/${verb}`);
    }
    await refreshInstances();
  } catch (error) {
    actionError.value = error instanceof ApiError ? error.message : String(error);
  } finally {
    busy[key] = false;
  }
}

function terminal(): void {
  openTerminal({
    kind: family.value === "zcode" ? "zcode" : "brand",
    brand: props.brand.id,
    id: props.instance.id,
    label: `${props.brand.label} · ${props.instance.name}`,
  });
}
</script>

<template>
  <div class="card inst-card" :style="{ '--state-color': undefined }">
    <div class="inst-head">
      <div>
        <div class="inst-name">{{ instance.name }}</div>
        <div class="inst-meta">
          <span v-if="instance.version">{{ instance.version }}</span>
          <span v-if="instance.lastPort">端口 {{ instance.lastPort }}</span>
          <span class="kind-chip">{{ brand.kind }}</span>
        </div>
      </div>
      <StateBadge :state="instance.state" />
    </div>

    <div v-if="instance.error" class="form-error">{{ instance.error }}</div>
    <div v-if="actionError" class="form-error">{{ actionError }}</div>

    <div class="inst-actions">
      <button
        v-if="instance.state !== 'running' && instance.state !== 'starting'"
        class="btn primary"
        :disabled="busy.launch"
        @click="launch"
      >启动</button>
      <button
        v-if="instance.state === 'running' || instance.state === 'starting'"
        class="btn"
        :disabled="busy.stop"
        @click="stop"
      >停止</button>
      <a
        v-if="openUrl && instance.state === 'running' && brand.kind !== 'tui'"
        class="btn"
        :href="openUrl"
        target="_blank"
        rel="noopener"
      >打开</a>
      <button v-if="instance.state === 'running'" class="btn" @click="terminal">终端</button>
      <button
        v-if="!confirmingDelete && instance.state !== 'running'"
        class="btn danger"
        style="margin-left: auto"
        @click="confirmingDelete = true"
      >删除</button>
      <template v-if="confirmingDelete">
        <button class="btn danger" :disabled="busy.remove" @click="remove">确认删除</button>
        <button class="btn" @click="confirmingDelete = false">取消</button>
      </template>
    </div>
  </div>
</template>
