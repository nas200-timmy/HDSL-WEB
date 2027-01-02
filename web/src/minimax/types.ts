// MiniMax Code 工作台内部模型：全部由 normalize.ts 从上游 snake_case wire 数据归一化得到。

export interface MinimaxServerStatus {
  running: boolean;
  ready: boolean;
  version: string;
  workspace: string;
  region: string;
  pid: number;
  startedAt: number;
  activeStreams: number;
}

export interface ModelInfo {
  providerId: string;
  modelId: string;
  displayName: string;
  providerName: string;
  providerKind: string;
  /** 上游来源：provider（config.yaml 供应商）/ minimax_api（官方 API Key）/ custom_provider（自建）。 */
  providerSource: string;
  /** 模型条目是手工填写（manual）还是从接口发现（discovered）。 */
  configurationSource: string;
  selected: boolean;
  variant: string;
  supportedVariants: string[];
  effortOptions: string[];
  thinkingMode: string;
  /** thinking_config.default_value：运行时自己声明的思考开关默认值（"true" / "false"）。 */
  thinkingDefaultValue: string;
  /** 运行时声明模型是否支持思考；未提供时为 undefined。 */
  reasoning?: boolean;
  /** 运行时给出的默认思考强度；空串表示未提供。 */
  defaultEffort: string;
  contextLimit: number;
  maxOutputTokens: number;
  /** 官方上下文窗口档位（如 [400000, 1000000]）；空数组表示该模型没有可选档位。 */
  contextWindowOptions: number[];
  /** 档位提示，键为档位值，官方枚举目前只有 higher_usage。 */
  contextWindowOptionHints: Record<string, string>;
  /** 档位徽标文案（如「推荐」），键为档位值。 */
  contextWindowOptionBadges: Record<string, string>;
  /** 档位徽标的悬停说明（如「日常使用更省额度」），键为档位值。 */
  contextWindowOptionTooltips: Record<string, string>;
  /** 官方默认档位；0 表示未提供。 */
  defaultContextLimit: number;
  advisorRecommended: boolean;
  imageInput: boolean;
  enabled: boolean;
}

export interface SessionItem {
  sessionId: string;
  agentName: string;
  title: string;
  workspaceDir: string;
  archived: boolean;
  createdAt: number;
  updatedAt: number;
  lastActiveAt: number;
  running: boolean;
  pinned: boolean;
  statusType: number;
  interactionMode: number;
  effectiveModel: string;
  effectiveModelVariant: string;
  canFork: boolean;
  canRewind: boolean;
}

export interface ToolCallItem {
  id: string;
  name: string;
  status: number;
  args: string;
  result: string;
  durationMs?: number;
  parentId?: string;
}

export interface MessageUsage {
  totalTokens?: number;
  contextWindow?: number;
  inputTokens?: number;
  outputTokens?: number;
}

export interface ContextComponent {
  kind: string;
  tokens: number;
}

export interface ContextSnapshot {
  usedTokens: number;
  contextWindowTokens: number;
  /** PROVIDER_USAGE_ANCHORED / LOCAL_ESTIMATE / FALLBACK_INPUT / COMPACTION_RESULT */
  source?: string;
  components: ContextComponent[];
}

export interface MessageItem {
  id: string;
  role: string;
  text: string;
  thinking: string;
  thinkingMs?: number;
  timestamp: number;
  toolCalls: ToolCallItem[];
  kind?: string;
  finishReason?: string;
  /** preparation_error.message 或 compaction_failed 的 error：上游把失败原因写在这里而不是 msg_content。 */
  errorText?: string;
  /** 服务端标记为未送达（kind === "undelivered"）的用户消息原因。 */
  undeliveredReason?: string;
  turnId?: string;
  usage?: MessageUsage;
  contextUsed?: number;
  contextWindow?: number;
  contextSource?: string;
  contextComponents?: ContextComponent[];
  deliverables: string[];
  canFork: boolean;
  canRewind: boolean;
  attachments?: MessageAttachmentItem[];
  /** 本地乐观插入、服务端快照里还没有的用户消息；服务端出现同文消息后即视为已落库。 */
  pending?: boolean;
  pendingAt?: number;
  /** 运行时的系统事件行（msg_type=3，如 todo_updated / entitlement_limit_reached），不是对话正文，展示前必须剔除。 */
  systemEvent?: boolean;
}

export interface MessageAttachmentItem {
  fileName: string;
  mimeType: string;
  filePath?: string;
  sizeBytes?: number;
  dataUrl?: string;
  isImage: boolean;
}

export interface PermissionItem {
  requestId: string;
  toolName: string;
  description: string;
  input: string;
  reason: string;
  ruleContents: string[];
  sessionId: string;
  agentName: string;
  allowAlways: boolean;
  createdAt: number;
}

export interface QuestionOption {
  id: string;
  label: string;
  description: string;
  recommended: boolean;
}

export interface QuestionStep {
  id: string;
  header: string;
  question: string;
  description: string;
  selectionMode: number; // 0 单选，1 多选
  allowOther: boolean;
  otherPlaceholder: string;
  required: boolean;
  options: QuestionOption[];
}

export interface QuestionItem {
  id: string;
  schemaVersion: number;
  title: string;
  agentName: string;
  sessionId: string;
  mode: string;
  planMarkdown: string;
  planPath: string;
  steps: QuestionStep[];
  presentation: {
    replaceComposer: boolean;
    showProgress: boolean;
    allowBackNavigation: boolean;
  };
  expiresAt: number;
}

export interface AccountState {
  state: string;
  generation: number;
  region?: string;
  buildEnv?: string;
  pendingLogin?: {
    loginId: string;
    userCode: string;
    expiresAtMs: number;
    verificationUri: string;
    verificationUriComplete?: string;
  };
  failure?: {
    code: string;
    message: string;
    retryable: boolean;
  };
}

export interface ModelProviderItem {
  id: string;
  name: string;
  kind: string;
  baseUrl: string;
  raw: Record<string, unknown>;
}

/** `/model-providers/list` 归一化后的供应商：模型选择器按它区分三类来源。 */
export interface ModelProviderRef {
  providerId: string;
  name: string;
  /** provider / minimax_api / custom_provider。 */
  source: string;
  /** minimax-managed（登录账号）/ minimax-api-key / custom / oauth。 */
  kind: string;
  baseUrl: string;
  enabled: boolean;
}

export interface PanelAccountOption {
  key: string;
  label: string;
  vendor: string;
  protocol: string;
  baseUrl: string;
  maskedKey: string;
  models: string[];
  defaultModel: string;
  /** 后端若直接给出已接入的 provider_id 就用它，否则前端按名称 + 接口地址匹配。 */
  providerId?: string;
}

export interface LinkPanelAccountResult {
  ok: boolean;
  synced: number;
  failed: number;
  providerId?: string;
  modelId?: string;
  errors: string[];
}
