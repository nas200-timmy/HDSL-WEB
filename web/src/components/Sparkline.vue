<script setup lang="ts">
import { computed } from "vue";

// Tiny SVG sparkline for the dashboard's CPU / memory history. Points are
// fractions 0..1, oldest first.

const props = defineProps<{
  points: number[];
  color?: string;
}>();

const W = 240;
const H = 44;
const PAD = 2;

const path = computed(() => {
  const pts = props.points;
  if (pts.length < 2) return "";
  const step = (W - PAD * 2) / (pts.length - 1);
  return pts
    .map((v, i) => {
      const x = PAD + i * step;
      const y = H - PAD - Math.min(1, Math.max(0, v)) * (H - PAD * 2);
      return `${i === 0 ? "M" : "L"}${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(" ");
});

const area = computed(() => {
  if (!path.value) return "";
  const last = props.points.length - 1;
  const step = (W - PAD * 2) / Math.max(1, last);
  const endX = PAD + last * step;
  return `${path.value} L${endX.toFixed(1)},${H - PAD} L${PAD},${H - PAD} Z`;
});
</script>

<template>
  <svg class="spark" :viewBox="`0 0 ${W} ${H}`" preserveAspectRatio="none">
    <path v-if="area" :d="area" :fill="color ?? '#3ddad7'" fill-opacity="0.08" />
    <path
      v-if="path"
      :d="path"
      fill="none"
      :stroke="color ?? '#3ddad7'"
      stroke-width="1.5"
      stroke-linejoin="round"
    />
  </svg>
</template>
