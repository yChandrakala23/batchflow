import { useState, type ChangeEvent, type FormEvent } from "react";
import { api, ApiError } from "./api";
import { number, parsePrompts, plural } from "./format";
import { Dialog } from "./ui";

const MOST_PROMPTS = 10_000;
const LONGEST = 20_000;

const randomKey = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");

export function NewBatch({ onClose, onCreated }: { onClose: () => void; onCreated: (id: string) => void }) {
  const [name, setName] = useState("");
  const [text, setText] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // A new key whenever the content changes; the same key when the same content is sent again.
  const [key, setKey] = useState(randomKey);
  const prompts = parsePrompts(text);

  const change = (value: string) => { setText(value); setKey(randomKey()); setError(null); };
  const readFile = async (event: ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file) return;
    change(await file.text());
    if (!name) setName(file.name.replace(/\.[^.]+$/, ""));
  };
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    const tooLong = prompts.findIndex((p) => p.length > LONGEST);
    if (prompts.length === 0) return setError("Enter at least one prompt.");
    if (prompts.length > MOST_PROMPTS) return setError(`A batch can have up to ${number(MOST_PROMPTS)} prompts. Split this into smaller batches.`);
    if (tooLong >= 0) return setError(`Prompt ${number(tooLong + 1)} is longer than ${number(LONGEST)} characters.`);
    setBusy(true);
    try {
      onCreated((await api.submit(name, prompts, key)).id);
    } catch (problem) {
      setError(problem instanceof ApiError ? problem.message : "Something went wrong.");
      setBusy(false);
    }
  };
  return (
    <Dialog title="New batch" onClose={onClose}>
      <form onSubmit={submit} noValidate>
        <label htmlFor="name">Name <span className="quiet">(optional)</span></label>
        <input id="name" value={name} maxLength={200} onChange={(e) => setName(e.target.value)} />
        <label htmlFor="prompts">Prompts, one per line</label>
        <textarea id="prompts" rows={10} value={text} onChange={(e) => change(e.target.value)} aria-invalid={error !== null} aria-describedby="prompts-note" />
        <div className="field-foot" id="prompts-note">
          {error ? <span className="bad" role="alert">{error}</span> : <span className="quiet">{plural(prompts.length, "prompt")}</span>}
          <label className="file">Load a text file<input type="file" accept=".txt,text/plain" onChange={readFile} /></label>
        </div>
        <div className="dialog-actions">
          <button type="button" onClick={onClose}>Close</button>
          <button className="primary" disabled={busy}>{busy ? "Submitting…" : "Submit batch"}</button>
        </div>
      </form>
    </Dialog>
  );
}
