import { useState, type FormEvent } from 'react';
import { LogIn } from 'lucide-react';
import { ApiError, getSignInNotice, login } from '../../api/client';
import { ErrorLine, Field } from '../../components/ModulePrimitives';

export function Login() {
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const notice = getSignInNotice();

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await login(email.trim(), password);
    } catch (failure) {
      setError(failure instanceof ApiError ? failure.message : 'The server could not be reached. Check the connection and try again.');
      setBusy(false);
    }
  };

  return <main className="login-page">
    <form className="login-card" onSubmit={submit}>
      <div className="brand">
        <div className="brand-mark" aria-hidden="true">IF</div>
        <div><strong>Intrafleettech</strong><small>FLEET TRACKING</small></div>
      </div>
      <h1>Sign in</h1>
      <p>Use the e-mail address and password your administrator gave you.</p>
      <Field label="E-mail address">
        <input type="email" autoComplete="username" required autoFocus value={email} onChange={event => setEmail(event.target.value)}/>
      </Field>
      <Field label="Password">
        <input type="password" autoComplete="current-password" required value={password} onChange={event => setPassword(event.target.value)}/>
      </Field>
      {notice && !error && <p className="form-ok" role="status">{notice}</p>}
      <ErrorLine message={error}/>
      <button className="primary wide-button" type="submit" disabled={busy}><LogIn/> {busy ? 'Signing in…' : 'Sign in'}</button>
    </form>
  </main>;
}
