import { useCallback, useEffect, useState } from "react";
import { api } from "../api";
import { Button, Card, Empty, Field, Input, useToast } from "../components/ui";

interface StyleProfile {
  id: string;
  name: string;
  promptFragment: string;
  negativeFragment: string;
}

interface Character {
  id: string;
  name: string;
  description: string;
}

// 风格档案与角色卡（§5）：可复用、agent 可按名引用（style_apply/character_apply）。
export default function Styles() {
  const toast = useToast();
  const [styles, setStyles] = useState<StyleProfile[]>([]);
  const [characters, setCharacters] = useState<Character[]>([]);

  const load = useCallback(() => {
    api.get<StyleProfile[]>("styles").then(setStyles).catch(() => {});
    api.get<Character[]>("characters").then(setCharacters).catch(() => {});
  }, []);

  useEffect(load, [load]);

  return (
    <div className="page stack-lg">
      <Card
        title="风格档案"
        desc="一套可复用的风格：提示词片段 + 负向词。对话里点名「用 xx 风格」agent 就会取它。"
      >
        <NewStyle onCreated={load} />
        {styles.length > 0 && (
          <div className="hr-list">
            {styles.map((s) => (
              <div key={s.id} className="hr-row">
                <div className="row-between">
                  <span className="weight-500">{s.name}</span>
                  <Button
                    size="sm"
                    variant="danger"
                    onClick={() =>
                      api
                        .post(`styles/${s.id}/delete`)
                        .then(() => {
                          load();
                          toast("info", `已删除风格「${s.name}」`);
                        })
                        .catch(() => toast("error", "删除失败"))
                    }
                  >
                    删除
                  </Button>
                </div>
                <div className="dim text-xs">{s.promptFragment}</div>
                {s.negativeFragment && (
                  <div className="dim mono text-xs">负向：{s.negativeFragment}</div>
                )}
              </div>
            ))}
          </div>
        )}
        {styles.length === 0 && <Empty>还没有风格档案。</Empty>}
      </Card>

      <Card
        title="角色卡"
        desc="角色一致性：名字 + 描述 + 参考图组。对话里点名角色，agent 把参考图作为 subject 参考带进生成。"
      >
        <NewCharacter onCreated={load} />
        {characters.length > 0 && (
          <div className="hr-list">
            {characters.map((c) => (
              <div key={c.id} className="hr-row">
                <div className="row-between">
                  <span className="weight-500">{c.name}</span>
                  <Button
                    size="sm"
                    variant="danger"
                    onClick={() =>
                      api
                        .post(`characters/${c.id}/delete`)
                        .then(() => {
                          load();
                          toast("info", `已删除角色「${c.name}」`);
                        })
                        .catch(() => toast("error", "删除失败"))
                    }
                  >
                    删除
                  </Button>
                </div>
                {c.description && <div className="dim text-xs">{c.description}</div>}
              </div>
            ))}
          </div>
        )}
        {characters.length === 0 && <Empty>还没有角色卡。</Empty>}
      </Card>
    </div>
  );
}

function NewStyle({ onCreated }: { onCreated: () => void }) {
  const toast = useToast();
  const [name, setName] = useState("");
  const [fragment, setFragment] = useState("");
  const [negative, setNegative] = useState("");

  const save = async () => {
    await api
      .post("styles", { name, promptFragment: fragment, negativeFragment: negative })
      .then(() => {
        setName("");
        setFragment("");
        setNegative("");
        onCreated();
        toast("ok", `风格「${name}」已保存`);
      })
      .catch((e) => toast("error", e instanceof Error ? e.message : "保存失败"));
  };

  return (
    <div className="stack">
      <Field label="风格名">
        <Input
          placeholder="如：胶片感"
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
      </Field>
      <Field label="提示词片段">
        <Input
          placeholder="如：胶片颗粒，暖色调，柔焦，35mm"
          value={fragment}
          onChange={(e) => setFragment(e.target.value)}
        />
      </Field>
      <Field label="负向词" hint="可选">
        <Input
          placeholder="如：塑料感，过曝"
          value={negative}
          onChange={(e) => setNegative(e.target.value)}
        />
      </Field>
      <div>
        <Button variant="primary" onClick={save} disabled={!name.trim() || !fragment.trim()}>
          建风格档案
        </Button>
      </div>
    </div>
  );
}

function NewCharacter({ onCreated }: { onCreated: () => void }) {
  const toast = useToast();
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");

  const save = async () => {
    await api
      .post("characters", { name, description })
      .then(() => {
        setName("");
        setDescription("");
        onCreated();
        toast("ok", `角色「${name}」已保存`);
      })
      .catch((e) => toast("error", e instanceof Error ? e.message : "保存失败"));
  };

  return (
    <div className="stack">
      <Field label="角色名">
        <Input
          placeholder="如：店猫阿黄"
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
      </Field>
      <Field label="描述">
        <Input
          placeholder="如：橘猫，绿眼睛，左耳缺一角"
          value={description}
          onChange={(e) => setDescription(e.target.value)}
        />
      </Field>
      <div>
        <Button variant="primary" onClick={save} disabled={!name.trim()}>
          建角色卡
        </Button>
      </div>
    </div>
  );
}
