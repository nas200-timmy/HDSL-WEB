import { X } from "lucide-react";
import { useRef } from "react";
import { useDialogFocus } from "../hooks/useDialogFocus";
import type { ApprovalDecision, UiItem } from "../types";
import { ApprovalCard } from "./ApprovalCard";

export function ApprovalDialog({
  item,
  close,
  respond,
}: {
  item: Extract<UiItem, { type: "approval" }>;
  close: () => void;
  respond: (decision: ApprovalDecision) => Promise<void>;
}) {
  const dialog = useRef<HTMLElement>(null);
  useDialogFocus(dialog, close);
  return (
    <div
      className="modal-layer approval-layer"
      onMouseDown={(event) => event.target === event.currentTarget && close()}
    >
      <section
        ref={dialog}
        className="approval-dialog"
        role="dialog"
        aria-modal="true"
        aria-label="Review approval request"
      >
        <header>
          <b>Review approval request</b>
          <button
            data-dialog-focus
            className="icon-button"
            aria-label="Close approval request"
            onClick={close}
          >
            <X />
          </button>
        </header>
        <ApprovalCard item={item} respond={respond} />
      </section>
    </div>
  );
}
