# 插件管理施工稿（P0：启用 / 停用）

> **状态**：施工稿（2026-12-12）。对应设计稿 [`plugin-management.md`](plugin-management.md)。
>
> **范围**：只做 P0——把桌面版 `ui-spec.md` §5 已有的「启用/停用」接到网页版。
> P1（搬家 + 发现页）、P2（锁 + 预演）、P3（迁移）等设计稿 §7 的九条决策定稿后再出。
>
> **这一版不依赖 §7 的任何一条**：P0 只碰"已装插件"，不碰目录、不碰版本、不碰锁。

## 0. 为什么 P0 先做

- 桌面版有这个功能（`ui-spec.md:104`），网页版没有——是缺口，不是新功能。
- 后端 `DshPluginPatch.setEnabled / disabledIds / insertedIds` 已经写完，且有单测，只差接线。
- 它是 P2 迁移的前提：迁移时"自动停用"用的就是同一个动作。
- 它单独可交付、可回滚，不引入任何新状态。

## 1. 顺序（不能换）

| # | 做什么 | 退出条件 |
|---|---|---|
| 1 | 读模型：`InstalledPlugin` 加 `enabled` 与 `switchable` | 列表接口能区分「已停用」「不可切换」 |
| 2 | 端点：`POST /api/instances/{id}/plugins/enabled` | 打开/关闭一个真实插件，`cordis.patch.yml` 真的变了 |
| 3 | 前端：行内开关 + 五态 | 面板里点开关，重启实例后行为对得上 |
| 4 | 文档与 CHANGELOG | 四份文档同步，没有一处还写着"启停待做" |

### 1.1 读模型

改 `InstancesApiServlet.listPlugins`：

- `enabled`：`DshPluginPatch.disabledIds(home, profile)` 里是否包含该包插入的 row id。
  一个包可能插入多个 row，**全部被禁**才算"已停用"，否则按"部分停用"处理（先只报 `enabled=false`，
  部分停用在 UI 上仍显示开关打开，但 tooltip 写明"有 N 行被单独停用"——P0 不做逐行控制）。
- `switchable`：`DshPluginPatch.insertedIds(home, profile, pkg)` 是否为空。
  为空意味着这个包没有可切换的加载项（`setEnabled` 会抛
  `This plugin declares no loader rows that can be switched`），UI 上把开关**置灰并写明原因**，
  而不是让用户点了才报错。

改 `web/src/types.ts` 的 `InstalledPlugin` 同步加两个字段。

**退出条件**：对当前实例（`cajian-2026-11-28`）调 `GET /api/instances/{id}/plugins`，
`dshmarket`、`dsh-pet`、两个第一方 TUI 插件的 `enabled` 都是 `true`，`switchable` 都为 `true`；
手工往 `cordis.patch.yml` 加一条 `disabled: true` 后，对应行变 `false`。

### 1.2 端点

`plugins()` 的 `segments[2]` 加 `case "enabled"`：

```
POST /api/instances/{id}/plugins/enabled
{ "package": "@scope/name", "enabled": false }
→ 200 { "package": "...", "enabled": false }
```

实现要点，三条都不能省：

1. **先拒绝未安装**：`DshVersionManager.isInstalled` 不成立时回 409 `not installed`，
   与 `changeTuiPlugin` 一致。
2. **拒绝不可切换**：`setEnabled` 抛的 `DshException` 转 409，文案照抄它的原话（它是给人看的）。
3. **写完交接属主**：`Privileges.handWrittenFile(patchFile, dataRoot)`。面板是 root，
   文件属主是 agent——不交接就是 §5.24 的翻版，表现是"停用后重启实例 EACCES"。

**不做**：不改 `active`。`active` 是 dsh 判的（`engines.dsh`），`enabled` 是人判的，
两个字段独立；停用一个本来就不会加载的插件，`active` 仍然是 `false`。

**退出条件**：
- 停用 → `cordis.patch.yml` 末尾出现该包的 `- id: … / disabled: true`；
- 启用 → 该块被移除，文件里其它内容（注释、`!!js`、账户路由那几段）**一字未变**；
- 对不存在的包回 409 且不写文件；
- `stat` 看属主仍是 `hdsl`，不是 `root`。

### 1.3 前端

改 `web/src/components/InstancePluginsPanel.tsx`：

- 每行右侧加开关（`role="switch"`），命中 `switchable=false` 时置灰 + tooltip。
- 五态徽章：`正常` / `不会加载：要求 dsh ^0.3` / `已停用` / `不可切换` / `安装中`。
  前四态来自 §3.1 的四态表 + `switchable`，`安装中` 沿用现有 `pending`。
- 开关是乐观更新：先翻，请求失败再翻回来并 toast；成功后不整页刷新。
- 页脚一行：`改动在实例重启后生效`——`cordis.patch.yml` 是启动时组合的，不提示会让人以为没生效。

**退出条件**：在浏览器里点开关，`cordis.patch.yml` 的 diff 与点击一致；重启实例，
插件真的不加载；再打开、重启，加载回来。

### 1.4 文档

同批提交里改：

- `README.md` 功能速览「界面插件」行：补「已装插件可停用/启用」。
- `CHANGELOG.md`「未发布」加一节。
- `docs/ui-spec.md` §5 插件页：注明网页版已实现 启用/停用，以及「不可切换」的置灰规则。
- `docs/build-from-scratch-prompt.md`：§4.2 页面清单补开关；附录 A.2 加
  `POST /api/instances/{id}/plugins/enabled`；附录 C 加一条坑（见 §4）。

## 2. 验收

```bash
# 后端
flock /tmp/hdsl-gradle.lock ./gradlew --no-daemon test --tests '*Plugin*'

# 前端
cd web && npm run typecheck && npm run build

# 真机（必须，静态检查看不出属主与重启行为）
#   1. 停用 dshmarket → 重启实例 → 终端里 dsh 启动日志不再挂载它
#   2. 启用回去 → 重启 → 挂载回来
#   3. stat -c '%U:%G %a' .../cordis.patch.yml   # hdsl:hdsl，不是 root
#   4. 手动往 patch 里写一段中文注释与一条 !!js，再开关一次，确认它们还在
```

**先红后绿**：每条用例先让它在旧代码上红一次（比如删掉 `handWrittenFile` 那行，
确认属主检查的用例真的会失败），再改回来。

## 3. 提交拆分

四条，各自可回滚：

1. `feat(plugins): 已装插件读得出启用状态` —— 读模型 + 单测
2. `feat(plugins): 停用/启用写回 profile 补丁层` —— 端点 + 属主交接 + 单测
3. `feat(web): 插件页加启用开关与五态徽章`
4. `docs(plugins): 记录启停与不可切换的规则`

每条正文写「为什么」，末尾 `验证：` 写实际跑过的命令与结果。

## 4. 要进附录 C 的坑（这次踩的）

- **`setEnabled` 对"没有可切换行"的包会抛异常**，不是静默成功。列表必须在读的时候就把
  `switchable` 算出来，否则用户点下去才看到 409。
- **面板以 root 写 `cordis.patch.yml`，必须 `handWrittenFile`**。这与 §5.24 同源，
  但触发点不同（那里是 `cordis.yml`，这里是补丁层），值得单独一条。
- **停用 ≠ 不加载**：`enabled=false` 只保证 loader 不挂载；包若通过别的方式被引入
  （被另一个包 `inject`），它仍可能出现在运行里。P0 不处理，写进文档的边界。

## 5. 不做（P0 边界）

- 不做目录、发现页、推荐（P1）。
- 不做版本锁、预演、迁移（P2）。
- 不做"部分停用"的逐行控制。
- 不自动重启实例；UI 只提示"重启生效"。

## 6. 回滚点

四条提交任何一条单独 revert 都安全：读模型加字段是增量的；端点新增不影响既有路径；
前端开关随字段有默认值；文档独立。P0 不写任何持久化状态，除 `cordis.patch.yml` 本身
——而它由 `DshPluginPatch` 按块增删，天然可逆。
