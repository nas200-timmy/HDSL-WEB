<script setup lang="ts">
import { computed, onMounted, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { auth, logout } from "./store/auth";
import { events, onEvent, stopEvents } from "./store/events";
import { refreshAll, refreshInstances, refreshTasks, refreshVersions } from "./store/instances";
import { refreshHealth, refreshSystem, system } from "./store/system";
import TerminalOverlay from "./components/TerminalOverlay.vue";

const route = useRoute();
const router = useRouter();

const isLoginPage = computed(() => route.name === "login");

const navItems = [
  { name: "overview", label: "概览", icon: "◈" },
  { name: "instances", label: "dsh 实例", icon: "▣" },
  { name: "brands", label: "品牌实例", icon: "❖" },
  { name: "tasks", label: "任务", icon: "⟳" },
  { name: "settings", label: "系统", icon: "⚙" },
];

let pollTimer: number | undefined;
let statsTimer: number | undefined;
let unsubscribe: (() => void) | undefined;

onMounted(async () => {
  if (auth.username !== null) {
    await refreshAll();
    await refreshVersions();
    await Promise.all([refreshHealth(), refreshSystem()]);
  }
  // Live events nudge a targeted refresh; the slow poll keeps the UI honest
  // when the socket is down.
  unsubscribe = onEvent((event) => {
    const type = String(event.type ?? "");
    if (type.startsWith("instance") || type === "log") void refreshInstances();
    if (type.startsWith("task")) void refreshTasks();
  });
  pollTimer = window.setInterval(() => {
    if (auth.username !== null) void refreshAll();
  }, 15000);
  statsTimer = window.setInterval(() => {
    if (auth.username !== null) {
      void refreshHealth();
      void refreshSystem();
    }
  }, 5000);
});

onUnmounted(() => {
  window.clearInterval(pollTimer);
  window.clearInterval(statsTimer);
  unsubscribe?.();
});

async function signOut(): Promise<void> {
  stopEvents();
  await logout();
  await router.push({ name: "login" });
}

const healthLabel = computed(() => {
  if (!system.health) return "面板离线";
  return `v${system.health.version}`;
});
</script>

<template>
  <div class="app-shell">
    <template v-if="!isLoginPage">
      <aside class="sidebar">
        <div class="brand-mark">
          <div class="brand-logo">H</div>
          <div class="brand-text">
            <strong>HDSL</strong>
            <span>web panel</span>
          </div>
        </div>
        <nav class="nav">
          <RouterLink
            v-for="item in navItems"
            :key="item.name"
            :to="{ name: item.name }"
            class="nav-link"
            active-class="active"
          >
            <span class="nav-icon">{{ item.icon }}</span>
            <span>{{ item.label }}</span>
          </RouterLink>
        </nav>
        <div class="sidebar-foot">
          <div class="conn" :class="{ on: events.connected }">
            <span class="dot" />事件通道{{ events.connected ? "在线" : "离线" }}
          </div>
          <div class="health">{{ healthLabel }}</div>
          <button class="ghost-btn" @click="signOut">登出 {{ auth.username }}</button>
        </div>
      </aside>
      <main class="main">
        <RouterView />
      </main>
      <TerminalOverlay />
    </template>
    <template v-else>
      <RouterView />
    </template>
  </div>
</template>
