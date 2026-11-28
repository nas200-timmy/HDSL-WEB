<script setup lang="ts">
import { computed } from "vue";
import { BRANDS, instances } from "../store/instances";

// Brand overview: one tile per family, sized by how many instances it holds.

const counts = computed(() =>
  BRANDS.map((b) => ({
    meta: b,
    list: instances.brands[b.id] ?? [],
    running: (instances.brands[b.id] ?? []).filter((i) => i.state === "running").length,
  })),
);

const zcodeCount = computed(() => instances.zcode.length);
const zcodeRunning = computed(() => instances.zcode.filter((i) => i.state === "running").length);
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>品牌实例</h1>
        <div class="sub">同一个品牌的版本装一次、所有实例共用；换实例不换端口、不重装</div>
      </div>
    </div>

    <div class="grid cols-3">
      <RouterLink
        v-for="c in counts"
        :key="c.meta.id"
        class="card"
        :to="{ name: 'brand-detail', params: { id: c.meta.id } }"
        style="text-decoration: none; color: inherit"
      >
        <div class="card-title" :style="{ color: c.meta.accent }">{{ c.meta.label }}</div>
        <div class="stat-value">{{ c.running }}<span class="stat-unit">/ {{ c.list.length }} 运行</span></div>
        <div style="margin-top: 8px">
          <span class="kind-chip">{{ c.meta.kind === "tui" ? "纯终端" : c.meta.kind === "hybrid" ? "网页+终端" : "网页+终端" }}</span>
        </div>
      </RouterLink>
      <RouterLink
        class="card"
        :to="{ name: 'brand-detail', params: { id: 'zcode' } }"
        style="text-decoration: none; color: inherit"
      >
        <div class="card-title" style="color: #e8a15a">ZCode（实验）</div>
        <div class="stat-value">{{ zcodeRunning }}<span class="stat-unit">/ {{ zcodeCount }} 运行</span></div>
        <div style="margin-top: 8px"><span class="kind-chip">独立品类</span></div>
      </RouterLink>
    </div>
  </div>
</template>
