/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../api";
import { I18N } from "../i18n";
import { toast } from "../store";
import type { Account, BrandId, ExternalInstance } from "../types";
import { errMsg } from "../utils";

/// 每行一个组件：共享一次账户列表请求，30 秒内不重复拉。
let cached: { at: number; list: Promise<Account[]> } | null = null;

function loadAccounts(): Promise<Account[]> {
  if (cached !== null && Date.now() - cached.at <= 30_000) {
    return cached.list;
  }
  const list = api
    .accounts()
    .then((r) => r.accounts)
    // 不缓存失败：品牌页会先弹开发者提权，账户请求可能正好撞在它前面。
    // 把 403 缓存成空列表 30 秒，会让下拉框看起来像“没有账户可用”。
    .catch(() => {
      cached = null;
      return [] as Account[];
    });
  cached = { at: Date.now(), list };
  return list;
}

/// 一行实例下面的「账户」条：选择 + 保存，以及服务器回报的注入状态。
///
/// 账户 key 从不下发，选项只显示 label；保存后不重启实例——注入变量只在
/// 启动时读取，所以状态会显示「重启后生效」，由使用者在卡片上按「重启」。
export function BrandAccountBar({
  brand,
  instance,
  onChanged,
}: {
  brand: BrandId;
  instance: ExternalInstance;
  onChanged: () => void;
}) {
  const navigate = useNavigate();
  const supported = instance.injection?.state !== "unsupported";
  const [accounts, setAccounts] = useState<Account[] | null>(null);
  const [value, setValue] = useState(instance.accountId ?? "");
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    setValue(instance.accountId ?? "");
  }, [instance.accountId]);

  useEffect(() => {
    if (!supported) return;
    let alive = true;
    void loadAccounts().then((list) => {
      if (alive) setAccounts(list);
    });
    return () => {
      alive = false;
    };
  }, [supported]);

  if (!supported) return null;

  const dirty = (instance.accountId ?? "") !== value;
  const injection = instance.injection;
  const state = injection?.state ?? "none";
  const label =
    state === "unsupported_protocol"
      ? "Anthropic 协议需中转，Codex 暂不支持直连"
      : state === "applied"
      ? I18N["dsh.brand.account.applied"]
      : state === "pending_restart"
        ? I18N["dsh.brand.account.pendingRestart"]
        : state === "pending_start"
          ? I18N["dsh.brand.account.pendingStart"]
          : state === "missing_account"
            ? I18N["dsh.brand.account.missing"]
            : state === "offline_account"
              ? I18N["dsh.brand.account.offline"]
              : state === "needs_model"
                ? I18N["dsh.brand.account.needsModel"]
                : I18N["dsh.brand.account.none"];
  const tone =
    state === "applied"
      ? "ok"
      : state === "unsupported_protocol" || state === "missing_account" || state === "offline_account" || state === "needs_model"
        ? "bad"
        : state === "pending_restart"
          ? "warn"
          : "muted";
  const selected = (accounts ?? []).find((account) => account.name === value);
  const selectedNeedsModel = selected != null && !selected.model?.trim()
    && (selected.models?.length ?? 0) === 0;

  const save = async () => {
    setSaving(true);
    try {
      await api.patchBrandInstance(brand, instance.id, { accountId: value || null });
      toast("success", I18N["dsh.brand.account.saved"]);
      onChanged();
    } catch (e) {
      toast("error", errMsg(e));
    } finally {
      setSaving(false);
    }
  };

  return (
    <span className="brand-account">
      <span className="brand-account-label">{I18N["dsh.brand.account"]}</span>
      <select
        className="input brand-account-select"
        value={value}
        disabled={saving}
        aria-label={I18N["dsh.brand.account"]}
        onChange={(e) => setValue(e.target.value)}
      >
        <option value="">{I18N["dsh.brand.account.none"]}</option>
        {(accounts ?? [])
          .filter((account) => account.kind !== "offline")
          .map((account) => {
            const unsupportedCodex = brand === "codex" && Boolean(account.protocol?.toLowerCase().includes("anthropic"));
            return (
              <option key={account.name} value={account.name} disabled={unsupportedCodex}>
                {account.label || account.vendor || account.name}
                {!account.model && !(account.models?.length ?? 0) ? "（未设模型）" : ""}
                {unsupportedCodex ? "（Anthropic 协议需中转，暂不支持）" : ""}
              </option>
            );
          })}
      </select>
      {dirty && (
        <button type="button" className="btn-text brand-account-save" disabled={saving} onClick={() => void save()}>
          {I18N["dsh.brand.account.save"]}
        </button>
      )}
      <span
        className={`brand-account-state ${tone}`}
        title={injection?.target ? `${I18N["dsh.brand.account.how"]}: ${injection.target}` : undefined}
      >
        {label}
      </span>
      {(state === "needs_model" || selectedNeedsModel) && (
        <>
          <button type="button" className="btn-text brand-account-fix"
                  onClick={() => navigate("/accounts")}>
            去填默认模型
          </button>
          <span className="brand-account-hint">
            账户注入需要一个默认模型；在「账户」里给它填上模型名后，回来重启实例即可。
          </span>
        </>
      )}
    </span>
  );
}
