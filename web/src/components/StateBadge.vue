<script setup lang="ts">
import { computed } from "vue";

// State pill shared by every instance card; the color double-drives the card's
// left edge via --state-color.

const STATE_COLORS: Record<string, string> = {
  running: "#4fbf67",
  starting: "#e8c15a",
  installing: "#7c9cff",
  stopping: "#e8c15a",
  stopped: "#67738a",
  created: "#67738a",
  not_installed: "#8a94a6",
  failed: "#e8677a",
  error: "#e8677a",
};

const STATE_LABELS: Record<string, string> = {
  running: "运行中",
  starting: "启动中",
  installing: "安装中",
  stopping: "停止中",
  stopped: "已停止",
  created: "待启动",
  not_installed: "未安装",
  failed: "异常",
  error: "异常",
};

const props = defineProps<{ state: string }>();

const color = computed(() => STATE_COLORS[props.state] ?? "#67738a");
const label = computed(() => STATE_LABELS[props.state] ?? props.state);
</script>

<template>
  <span class="state-badge" :data-state="state" :style="{ '--state-color': color }">
    <span class="dot" />{{ label }}
  </span>
</template>
