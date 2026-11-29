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
import { AccountsManager } from "../components/AccountsManager";
import { I18N } from "../i18n";

/// 账户页：与头像弹窗共用同一套管理界面（聊天「模型服务」的两栏结构）。
export function AccountsPage() {
  return (
    <div className="page-content scroll" style={{ gap: 10 }}>
      <div className="card toolbar-row">
        <span style={{ fontSize: 14, fontWeight: 600 }}>{I18N["account"]}</span>
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          账户的默认模型就是品牌实例注入时使用的模型
        </span>
      </div>
      <AccountsManager />
    </div>
  );
}
