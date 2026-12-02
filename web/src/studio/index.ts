// Studio 模块入口——整合进面板的前端 SPA
// Studio 不再是独立部署的应用，而是面板的一个功能模块。
// 表面上仍然是"实例"，但前端已经完全融入面板。

export { StudioPage } from "./StudioPage";
export { StudioProvider, useStudio } from "./StudioContext";
export { createStudioApi, type StudioApi, type Job, type Asset, type ProviderInfo, type LlmProfileInfo, type ChatSession } from "./studioApi";
