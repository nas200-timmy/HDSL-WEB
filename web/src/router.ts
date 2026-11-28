import { createRouter, createWebHistory } from "vue-router";
import { BASE } from "./api/client";
import { auth } from "./store/auth";

const router = createRouter({
  // The servlet serves this SPA under BASE ("" or a subpath); client-side
  // routes live inside that mount.
  history: createWebHistory(BASE || "/"),
  routes: [
    { path: "/login", name: "login", component: () => import("./views/LoginView.vue") },
    { path: "/", name: "overview", component: () => import("./views/OverviewView.vue") },
    { path: "/instances", name: "instances", component: () => import("./views/InstancesView.vue") },
    { path: "/brands", name: "brands", component: () => import("./views/BrandsView.vue") },
    { path: "/brands/:id", name: "brand-detail", component: () => import("./views/BrandDetailView.vue") },
    { path: "/tasks", name: "tasks", component: () => import("./views/TasksView.vue") },
    { path: "/settings", name: "settings", component: () => import("./views/SettingsView.vue") },
  ],
});

router.beforeEach((to) => {
  const authed = auth.username !== null;
  if (!auth.ready) return true; // the boot probe decides; see main.ts
  if (to.name !== "login" && !authed) return { name: "login" };
  if (to.name === "login" && authed) return { name: "overview" };
  return true;
});

export default router;
