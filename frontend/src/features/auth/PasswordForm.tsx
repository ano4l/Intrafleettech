import { useState } from 'react';
import { changePassword } from '../../api/client';
import { useAction } from '../../app/state';
import { Dialog, ErrorLine, Field } from '../../components/ModulePrimitives';

const MIN_LENGTH = 12;

/** Any signed-in user changes their own password. It ends all their sessions, so they sign in again afterwards. */
export function PasswordForm({ onClose }: { onClose: () => void }) {
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [repeat, setRepeat] = useState('');
  const action = useAction();
  const mismatch = repeat !== '' && repeat !== next;
  const ready = current !== '' && next.length >= MIN_LENGTH && repeat === next && next !== current;
  // On success the session is cleared and the sign-in page replaces this dialog; nothing more to do here.
  const save = () => void action.run(() => changePassword(current, next));
  return <Dialog title="Change your password" onClose={onClose}
    footer={<><button type="button" className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" form="password-form" disabled={action.busy || !ready}>{action.busy ? 'Saving…' : 'Change password'}</button></>}>
    <form id="password-form" className="form-grid single" onSubmit={event => { event.preventDefault(); if (ready) save(); }}>
      <Field label="Current password">
        <input type="password" autoComplete="current-password" value={current} maxLength={200} onChange={event => setCurrent(event.target.value)} autoFocus/>
      </Field>
      <Field label="New password" hint={next !== '' && next === current ? 'Choose a password different from the current one.' : `At least ${MIN_LENGTH} characters.`}>
        <input type="password" autoComplete="new-password" value={next} maxLength={200} onChange={event => setNext(event.target.value)}/>
      </Field>
      <Field label="New password again" hint={mismatch ? 'The two new passwords are not the same.' : undefined}>
        <input type="password" autoComplete="new-password" value={repeat} maxLength={200} aria-invalid={mismatch} onChange={event => setRepeat(event.target.value)}/>
      </Field>
    </form>
    <p className="footnote dialog-note">You will be signed out on every device and sign in again with the new password.</p>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
