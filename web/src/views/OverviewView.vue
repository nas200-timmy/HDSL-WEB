<script setup lang="ts">
import { computed } from "vue";
import Sparkline from "../components/Sparkline.vue";
import DshInstanceCard from "../components/DshInstanceCard.vue";
import BrandInstanceCard from "../components/BrandInstanceCard.vue";
import { BRANDS, instances, runningCount, totalCount } from "../store/instances";
import { system } from "../store/system";
import { auth } from "../store/auth";

// Dashboard: system vitals, active tasks, and every running instance across
// families on one screen.

const cpuPct = computed(() =>
  system.cpuHistory.length > 0 ? Math.round(system.cpuHistory[system.cpuHistory.length - 1] * 100) : null,
);
const memPct = computed(() =>
  system.memHistory.length > 0 ? Math.round(system.memHistory[system.memHistory.length - 1] * 100) : null,
);
const activeTasks = computed(() => instances.tasks.filter((t) => t.state === "running"));

const runningDsh = computed(() => instances.dsh.filter((i) => i.state === "running"));
const runningBrands = computed(() =>
  BRANDS.flatMap((b) =>
    (instances.brands[b.id] ?? [])
      .filter((i) => i.state === "running")
      .map((i) => ({ brand: b, instance: i })),
  ),
);
const runningZcode = computed(() => instances.zcode.filter((i) => i.state === "running"));

const zcodeMeta = { id: "zcode", label: "ZCode", kind: "hybrid" as const, accent: "#e8a15a" };
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>概览</h1>
        <div class="sub">{{ auth.username }} · {{ system.health ? `面板 v${system.health.version}` : "面板状态未知" }}</div>
      </div>
    </div>

    <div class="grid cols-4">
      <div class="card">
        <div class="card-title">实例</div>
        <div class="stat-value">{{ runningCount }}<span class="stat-unit">/ {{ totalCount }} 运行</span></div>
      </div>
      <div class="card">
        <div class="card-title">CPU</div>
        <div class="stat-value">{{ cpuPct === null ? "—" : cpuPct }}<span class="stat-unit">%</span></div>
        <Sparkline :points="system.cpuHistory" color="#3ddad7" />
      </div>
      <div class="card">
        <div class="card-title">内存</div>
        <div class="stat-value">{{ memPct === null ? "—" : memPct }}<span class="stat-unit">%</span></div>
        <Sparkline :points="system.memHistory" color="#7c9cff" />
      </div>
      <div class="card">
        <div class="card-title">运行中的任务</div>
        <div class="stat-value">{{ activeTasks.length }}</div>
      </div>
    </div>

    <template v-if="activeTasks.length > 0">
      <div class="section-label">活跃任务</div>
      <div v-for="task in activeTasks" :key="task.id" class="task-row">
        <span class="task-kind">{{ task.kind }}</span>
        <span class="task-msg">{{ task.message }}</span>
        <span class="progress" :class="{ indeterminate: task.fraction < 0 }">
          <i :style="{ width: Math.max(0, task.fraction * 100) + '%' }" />
        </span>
      </div>
    </template>

    <div class="section-label">运行中的实例</div>
    <div v-if="runningDsh.length + runningBrands.length + runningZcode.length === 0" class="empty">
      还没有运行中的实例。到「dsh 实例」或「品牌实例」页启动一个。
    </div>
    <div v-else class="grid cols-2">
      <DshInstanceCard v-for="i in runningDsh" :key="i.id" :instance="i" />
      <BrandInstanceCard v-for="p in runningBrands" :key="p.instance.id" :brand="p.brand" :instance="p.instance" />
      <BrandInstanceCard v-for="i in runningZcode" :key="i.id" :brand="zcodeMeta" :instance="i" family="zcode" />
    </div>
  </div>
</template>
