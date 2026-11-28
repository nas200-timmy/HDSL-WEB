import { createApp } from "vue";
import App from "./App.vue";
import router from "./router";
import { probeAuth, auth } from "./store/auth";
import { startEvents } from "./store/events";
import "./styles/main.css";

async function boot(): Promise<void> {
  await probeAuth();
  const app = createApp(App);
  app.use(router);
  app.mount("#app");
  // The /ws gateway is behind the session filter; only connect once a
  // session exists. Login triggers startEvents again after the handshake.
  if (auth.username !== null) startEvents();
}

void boot();
