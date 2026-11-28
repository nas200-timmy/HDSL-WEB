<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { useRoute } from "vue-router";
import BrandInstanceCard from "../components/BrandInstanceCard.vue";
import { ApiError, api } from "../api/client";
import { BRANDS, createBrand, instances, refreshInstances, type BrandMeta } from "../store/instances";

// One brand family: installed releases, the install flow for new versions,
// and its instances. ZCode borrows this page with its own endpoints.

const route = useRoute();
const brandId = computed(() => String(route.params.id));
const isZcode = computed(() => brandId.value === "zcode");
const meta = computed<BrandMeta>(
  () =>
    BRANDS.find((b) => b.id === brandId.value) ?? {
      id: "zcode",
      label: "ZCode（实验）",
      kind: "hybrid",
      accent: "#e8a15a",
    },
);

const list = computed(() =>
  isZcode.value ? instances.zcode : (instances.brands[brandId.value] ?? []),
);

const versions = ref<{ versions: string[]; latest?: string; releases?: string[] } | null>(null);
const versionsError = ref<string | null>(null);

const showCreate = ref(false);
const form = reactive({ name: "", version: "" });
const creating = ref(false);
const createError = ref<string | null>(null);

onMounted(async () => {
  await refreshVersionsCatalog();
});

async function refreshVersionsCatalog(): Promise<void> {
  if (isZcode.value) {
    versions.value = null; // zcode has no version catalog endpoint
    return;
  }
  try {
    const body = await api.get<{ versions: { version?: string }[] | string[]; latest?: string }>(
      `/brands/${brandId.value}/versions`,
    );
    const list = (body.versions ?? []).map((v) => (typeof v === "string" ? v : String(v.version ?? "")));
    versions.value = { versions: list, latest: body.latest };
  } catch (error) {
    versionsError.value = error instanceof ApiError ? error.message : String(error);
  }
}

async function submit(): Promise<void> {
  creating.value = true;
  createError.value = null;
  try {
    if (isZcode.value) {
      await api.post("/zcode/instances", { name: form.name });
      await refreshInstances();
    } else {
      await createBrand(brandId.value, form.name, form.version || undefined);
    }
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
        <h1 :style="{ color: meta.accent }">{{ meta.label }}</h1>
        <div class="sub">
          {{ list.length }} 个实例
          <span v-if="versions?.latest"> · 最新版本 {{ versions.latest }}</span>
        </div>
      </div>
      <button class="btn primary" @click="showCreate = true">新建实例</button>
    </div>

    <div v-if="versionsError" class="form-error">版本目录：{{ versionsError }}</div>
    <div v-if="list.length === 0" class="empty">这个品类还没有实例。</div>
    <div v-else class="grid cols-2">
      <BrandInstanceCard
        v-for="i in list"
        :key="i.id"
        :brand="meta"
        :instance="i"
        :family="isZcode ? 'zcode' : 'brand'"
      />
    </div>

    <div v-if="showCreate" class="modal-backdrop" @click.self="showCreate = false">
      <form class="modal" @submit.prevent="submit">
        <h3>新建 {{ meta.label }} 实例</h3>
        <div class="field">
          <label>名称</label>
          <input v-model="form.name" class="input" placeholder="work" />
        </div>
        <div v-if="versions && versions.versions.length > 0" class="field">
          <label>版本（留空用默认）</label>
          <select v-model="form.version" class="input">
            <option value="">默认</option>
            <option v-for="v in versions.versions" :key="v" :value="v">{{ v }}</option>
          </select>
        </div>
        <div class="form-error">{{ createError }}</div>
        <div class="modal-actions">
          <button class="btn" type="button" @click="showCreate = false">取消</button>
          <button class="btn primary" type="submit" :disabled="creating || !form.name">创建</button>
        </div>
      </form>
    </div>
  </div>
</template>
