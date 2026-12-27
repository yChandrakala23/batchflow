import { useEffect, useState, type FormEvent } from "react";
import { api, ApiError, SIGNED_OUT } from "./api";
import { BatchPage } from "./BatchPage";
import { NewBatch } from "./NewBatch";
import { OverviewPage } from "./OverviewPage";

function useHash(): string {
  const [hash, setHash] = useState(location.hash);
  useEffect(() => {
    const update = () => { setHash(location.hash); window.scrollTo(0, 0); };
    window.addEventListener("hashchange", update);
    return () => window.removeEventListener("hashchange", update);
  }, []);
  return hash;
}

const Logo = () => (
  <svg viewBox="0 0 16 16" width="18" height="18" aria-hidden="true"><path fill="currentColor" d="M1 2h14v3H1zM1 6.5h10v3H1zM1 11h6v3H1z" /></svg>
);

function SignIn({ onSignedIn }: { onSignedIn: () => void }) {
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    setBusy(true);
    setError(null);
    try {
      await api.signIn(String(form.get("username")), String(form.get("password")));
      onSignedIn();
    } catch (problem) {
      const status = problem instanceof ApiError ? problem.status : 0;
      setError(status === 401 ? "The name or password is wrong." : status === 403 ? "Your sign-in page was out of date. Try again." : "Can't reach the server. Try again.");
      setBusy(false);
    }
  };
  return (
    <main className="sign-in">
      <h1><Logo /> BatchFlow</h1>
      <form onSubmit={submit}>
        <label htmlFor="username">Name</label>
        <input id="username" name="username" autoComplete="username" required autoFocus />
        <label htmlFor="password">Password</label>
        <input id="password" name="password" type="password" autoComplete="current-password" required />
        {error && <p className="bad" role="alert">{error}</p>}
        <button className="primary" disabled={busy}>{busy ? "Signing in…" : "Sign in"}</button>
      </form>
    </main>
  );
}

export function App() {
  const [user, setUser] = useState<string | null | undefined>(undefined); // undefined: not known yet
  const [creating, setCreating] = useState(false);
  const [unreachable, setUnreachable] = useState(false);
  const hash = useHash();
  const batch = hash.match(/^#\/batches\/([0-9a-f-]{36})$/)?.[1];

  const check = () => {
    setUnreachable(false);
    api.session().then((s) => setUser(s.user)).catch((e) => (e instanceof ApiError && e.status === 401 ? setUser(null) : setUnreachable(true)));
  };
  useEffect(() => {
    const signedOut = () => { setUser(null); setCreating(false); };
    window.addEventListener(SIGNED_OUT, signedOut);
    check();
    return () => window.removeEventListener(SIGNED_OUT, signedOut);
  }, []);

  if (unreachable) return <main className="sign-in"><h1><Logo /> BatchFlow</h1><p>Can't reach the server.</p><button onClick={check}>Try again</button></main>;
  if (user === undefined) return null;
  if (user === null) return <SignIn onSignedIn={check} />;
  return (
    <>
      <header>
        <a className="brand" href="#/"><Logo /> BatchFlow</a>
        <button className="primary" onClick={() => setCreating(true)}>New batch</button>
        <button className="plain" onClick={() => api.signOut().catch(() => {}).finally(() => { setUser(undefined); check(); })}>Sign out</button>
      </header>
      <main>{batch ? <BatchPage key={batch} id={batch} /> : <OverviewPage onNew={() => setCreating(true)} />}</main>
      {creating && <NewBatch onClose={() => setCreating(false)} onCreated={(id) => { setCreating(false); location.hash = `#/batches/${id}`; }} />}
    </>
  );
}
